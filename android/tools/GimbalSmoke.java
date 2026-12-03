import com.panoluna.app.camera.CameraClient;
import com.panoluna.app.camera.Gimbal;
import com.panoluna.app.data.Settings;
import com.panoluna.app.net.CameraConnection;
import com.panoluna.app.proto.Proto;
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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** End-to-end JVM test for surviving one timed-out GET_ANGLE and rejecting its late reply. */
public final class GimbalSmoke {
    private static int failures;

    public static void main(String[] args) {
        ServerSocket server = null;
        ExecutorService serverWorker = Executors.newSingleThreadExecutor();
        CameraConnection connection = new CameraConnection();
        AtomicReference<Throwable> serverFailure = new AtomicReference<Throwable>();
        AtomicReference<String> gimbalLog = new AtomicReference<String>();
        AtomicInteger getCalls = new AtomicInteger();

        try {
            server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
            final ServerSocket serverSocket = server;
            Future<?> serving = serverWorker.submit(new Runnable() {
                @Override
                public void run() {
                    try (Socket peer = serverSocket.accept()) {
                        peer.setSoTimeout(8000);
                        InputStream input = peer.getInputStream();
                        OutputStream output = peer.getOutputStream();
                        if (readFrame(input) == null) {
                            throw new IOException("client closed before UCD2 hello");
                        }
                        int sequence = 1;
                        while (true) {
                            byte[] raw = readFrame(input);
                            if (raw == null) {
                                return;
                            }
                            Ucd2.Frame request = decode(raw);
                            Integer action = new Proto.Reader(request.payload).intOrNull(1);
                            if (request.code != ProtoCodes.GIMBAL_CONTROL || action == null) {
                                throw new IOException("unexpected command " + request.code);
                            }
                            if (action == ProtoCodes.GimbalAction.SET_ANGLE) {
                                output.write(response(sequence++, request.requestId, angleAtOrigin()));
                                output.flush();
                            } else if (action == ProtoCodes.GimbalAction.GET_ANGLE) {
                                if (getCalls.incrementAndGet() == 1) {
                                    // Let the transport time out this read, then return its stale reply
                                    // after the planner has already issued a fresh requestId.
                                    Thread.sleep(850L);
                                }
                                output.write(response(sequence++, request.requestId, angleAtOrigin()));
                                output.flush();
                            } else {
                                throw new IOException("unexpected gimbal action " + action);
                            }
                        }
                    } catch (Throwable error) {
                        serverFailure.set(error);
                    }
                }
            });

            Settings settings = new Settings(600L);
            CameraClient camera = new CameraClient(settings, connection);
            Gimbal gimbal = new Gimbal(settings);
            gimbal.setLogListener(new Gimbal.LogListener() {
                @Override
                public void onGimbalAngle(String message) {
                    gimbalLog.set(message);
                }
            });
            connection.connect("127.0.0.1", server.getLocalPort(), null, 2000L);

            final boolean[] reached = new boolean[1];
            gimbal.driveToAngleMeasured(0f, 0f, 5000L, camera, new Gimbal.Callback() {
                @Override
                public void onDone(boolean value) {
                    reached[0] = value;
                }
            });

            check(reached[0], "one GET_ANGLE timeout does not stop a confirmed move");
            check(getCalls.get() >= 6, "move still gathers repeated measured samples");
            String detail = gimbalLog.get();
            check(detail != null && detail.contains("повтор 1/2 с новым requestId"),
                    "gimbal log records the bounded GET_ANGLE retry");

            connection.disconnect();
            try {
                serving.get(2L, TimeUnit.SECONDS);
            } catch (Exception error) {
                check(false, "fake camera failed: " + error);
            }
            check(serverFailure.get() == null, "fake camera served the delayed and retried reads");
        } catch (Throwable error) {
            check(false, "gimbal smoke setup failed: " + error);
        } finally {
            connection.disconnect();
            if (server != null) {
                try {
                    server.close();
                } catch (IOException ignored) { }
            }
            serverWorker.shutdownNow();
        }

        System.out.println(failures == 0 ? "GIMBAL OK" : failures + " GIMBAL ERRORS");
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

    private static byte[] angleAtOrigin() {
        return new Proto.Writer()
                .int32(1, 0)
                .float32(2, 0f)
                .float32(3, 0f)
                .float32(4, 0f)
                .toByteArray();
    }

    private static byte[] readFrame(InputStream input) throws IOException {
        byte[] header = readHeader(input);
        if (header == null) {
            return null;
        }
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

    private static byte[] readHeader(InputStream input) throws IOException {
        byte[] header = new byte[Ucd2.HEADER_SIZE + Ucd2.LENGTH_SIZE];
        int offset = 0;
        while (offset < header.length) {
            int count = input.read(header, offset, header.length - offset);
            if (count < 0) {
                if (offset == 0) {
                    return null;
                }
                throw new IOException("truncated UCD2 header");
            }
            offset += count;
        }
        return header;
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
