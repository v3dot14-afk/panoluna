import com.panoluna.app.net.CameraConnection;
import com.panoluna.app.proto.ProtoCodes;
import com.panoluna.app.proto.Ucd2;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Transport regression test: a late GET_ANGLE reply must not satisfy its retry. */
public final class TransportSmoke {
    private static int failures;

    public static void main(String[] args) {
        ServerSocket server = null;
        ExecutorService serverWorker = Executors.newSingleThreadExecutor();
        CameraConnection connection = new CameraConnection();
        AtomicReference<Throwable> serverFailure = new AtomicReference<Throwable>();
        AtomicInteger notifications = new AtomicInteger();

        try {
            server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            final ServerSocket serverSocket = server;
            Future<?> serving = serverWorker.submit(new Runnable() {
                @Override
                public void run() {
                    try (Socket peer = serverSocket.accept()) {
                        peer.setSoTimeout(5000);
                        InputStream input = peer.getInputStream();
                        OutputStream output = peer.getOutputStream();
                        readFrame(input); // UCD2 hello
                        Ucd2.Frame first = decode(readFrame(input));
                        Ucd2.Frame second = decode(readFrame(input));
                        if (first.code != ProtoCodes.GIMBAL_CONTROL
                                || second.code != ProtoCodes.GIMBAL_CONTROL
                                || first.requestId == second.requestId) {
                            throw new AssertionError("GET_ANGLE retry must use a fresh requestId");
                        }
                        output.write(response(1, first.requestId, new byte[]{0x11}));
                        output.write(response(2, second.requestId, new byte[]{0x22}));
                        output.flush();
                    } catch (Throwable error) {
                        serverFailure.set(error);
                    }
                }
            });

            connection.setListener(new CameraConnection.Listener() {
                @Override
                public void onNotification(Ucd2.Frame frame) {
                    notifications.incrementAndGet();
                }

                @Override
                public void onDisconnected(String reason) { }

                @Override
                public void onVideoFrame(byte[] annexB) { }
            });
            connection.connect("127.0.0.1", server.getLocalPort(), null, 2000L);

            CompletableFuture<Ucd2.Frame> first = connection.request(
                    ProtoCodes.GIMBAL_CONTROL, new byte[0], 120L);
            int timedOutId = -1;
            try {
                first.get(2L, TimeUnit.SECONDS);
                check(false, "first GET_ANGLE times out");
            } catch (ExecutionException expected) {
                Throwable cause = expected.getCause();
                check(cause instanceof CameraConnection.RequestTimeoutException,
                        "transport exposes a typed request timeout");
                if (cause instanceof CameraConnection.RequestTimeoutException) {
                    timedOutId = ((CameraConnection.RequestTimeoutException) cause).requestId;
                }
            } catch (Exception error) {
                check(false, "unexpected first GET_ANGLE result: " + error);
            }

            CompletableFuture<Ucd2.Frame> retry = connection.request(
                    ProtoCodes.GIMBAL_CONTROL, new byte[0], 1500L);
            try {
                Ucd2.Frame reply = retry.get(2L, TimeUnit.SECONDS);
                check(reply.requestId != timedOutId,
                        "retry response is correlated to a different requestId");
                check(reply.payload.length == 1 && reply.payload[0] == 0x22,
                        "late first response does not satisfy the retry");
            } catch (Exception error) {
                check(false, "retry did not receive its own response: " + error);
            }

            try {
                serving.get(2L, TimeUnit.SECONDS);
            } catch (Exception error) {
                check(false, "fake camera failed: " + error);
            }
            check(serverFailure.get() == null, "fake camera observed both GET_ANGLE requests");
            check(notifications.get() == 0,
                    "late command response is dropped, not misreported as a notification");
        } catch (Throwable error) {
            check(false, "transport smoke setup failed: " + error);
        } finally {
            connection.disconnect();
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) { }
            }
            serverWorker.shutdownNow();
        }

        System.out.println(failures == 0 ? "TRANSPORT OK" : failures + " TRANSPORT ERRORS");
        System.exit(failures == 0 ? 0 : 1);
    }

    private static void check(boolean condition, String description) {
        if (condition) {
            System.out.println("ok   " + description);
        } else {
            failures++;
            System.out.println("FAIL " + description);
        }
    }

    private static byte[] readFrame(InputStream input) throws IOException {
        byte[] header = readExactly(input, Ucd2.HEADER_SIZE + Ucd2.LENGTH_SIZE);
        int declared = Ucd2.intLe(header, Ucd2.HEADER_SIZE);
        if (declared < 0 || declared > Ucd2.MAX_DECLARED) {
            throw new IOException("invalid UCD2 length: " + declared);
        }
        byte[] tail = readExactly(input, declared + Ucd2.TRAILER_SIZE);
        ByteArrayOutputStream result = new ByteArrayOutputStream(header.length + tail.length);
        result.write(header, 0, header.length);
        result.write(tail, 0, tail.length);
        return result.toByteArray();
    }

    private static byte[] readExactly(InputStream input, int length) throws IOException {
        byte[] result = new byte[length];
        int offset = 0;
        while (offset < length) {
            int count = input.read(result, offset, length - offset);
            if (count < 0) {
                throw new IOException("unexpected end of UCD2 stream");
            }
            offset += count;
        }
        return result;
    }

    private static Ucd2.Frame decode(byte[] raw) throws IOException {
        Ucd2.FrameAssembler assembler = new Ucd2.FrameAssembler();
        assembler.append(raw, raw.length);
        List<Ucd2.Frame> frames = assembler.drain();
        if (frames.size() != 1) {
            throw new IOException("expected one UCD2 command, got " + frames.size());
        }
        return frames.get(0);
    }

    private static byte[] response(int sequence, int requestId, byte[] payload) {
        byte[] body = new byte[Ucd2.COMMAND_HEADER_SIZE + payload.length];
        Ucd2.putShortLe(body, 0, ProtoCodes.RESPONSE_OK);
        body[2] = (byte) Ucd2.DIRECTION_RESPONSE;
        Ucd2.putShortLe(body, 3, requestId);
        Ucd2.putIntLe(body, 5, Ucd2.COMMAND_CONSTANT);
        System.arraycopy(payload, 0, body, Ucd2.COMMAND_HEADER_SIZE, payload.length);
        return Ucd2.frame(Ucd2.TYPE_FILE, sequence, body);
    }
}
