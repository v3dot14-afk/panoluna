package com.panoluna.app.camera;

import android.os.Handler;
import android.os.Looper;

import com.panoluna.app.data.Settings;
import com.panoluna.app.net.CameraConnection;
import com.panoluna.app.proto.Messages;
import com.panoluna.app.proto.Proto;
import com.panoluna.app.proto.ProtoCodes;
import com.panoluna.app.proto.Ucd2;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Высокоуровневые команды камере и разбор ответов протокола {@code insta360.messages}.
 *
 * Операции с I/O выполняются в пуле потоков, обратные вызовы выполняются в потоке интерфейса. Ответ камеры
 * сам по себе не подтверждает, что настройка применена: для ряда команд прошивка отвечает
 * одинаковым кодом. В частности, статус режима/скорости по отдельному запросу не читается.
 * Параметры фото доступны на отдельной странице настроек камеры; каждое изменение
 * сверяется последующим GET/readback, поскольку транспортного ответа недостаточно.
 */
public final class CameraClient {

    /** Простой обратный вызов, всегда выполняемый в главном потоке. */
    public interface Callback<T> {
        void onResult(T value);

        void onError(String message);
    }

    private final Settings settings;
    private final CameraConnection connection;
    private final Handler main = new Handler(Looper.getMainLooper());
    // Используется пул, а не один поток: enterLiveView и awaitCaptureIdle могут ждать ответа
    // несколько секунд и заблокировали бы общий поток ввода-вывода, задерживая другие команды
    // (например, enterPanoMode). Камера сопоставляет запросы по requestId, поэтому их можно
    // отправлять параллельно.
    private final ExecutorService io = Executors.newFixedThreadPool(4);
    private volatile String lastError;

    public CameraClient(Settings settings, CameraConnection connection) {
        this.settings = settings;
        this.connection = connection;
    }

    public CameraConnection getConnection() {
        return connection;
    }

    public String getLastError() {
        return lastError;
    }

    void rememberError(String reason) {
        lastError = reason;
    }

    /** Выполняет команду в потоке ввода-вывода и передаёт результат в главный поток. */
    private <T> void run(final int code, final byte[] payload, final long timeoutMs,
                         final ValueReader<T> reader, final Callback<T> callback) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    Ucd2.Frame frame = connection.request(code, payload, timeoutMs).get();
                    final T value = reader.read(frame);
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onResult(value);
                        }
                    });
                } catch (final Exception e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onError(describeError(e));
                        }
                    });
                }
            }
        });
    }

    private interface ValueReader<T> {
        T read(Ucd2.Frame frame) throws Exception;
    }

    private static String describeError(Exception e) {
        Throwable cause = e.getCause() != null ? e.getCause() : e;
        String message = cause.getMessage();
        return message == null ? cause.getClass().getSimpleName() : message;
    }

    // ---- Состояние ----

    public static final class CameraInfo {
        public String model;
        public String serial;
        public String firmware;
    }

    public static final class CameraStatus {
        public Integer batteryPercent;
        public Long freeSpaceBytes;
        public Long totalSpaceBytes;
        public Integer captureState;
        public Integer captureSeconds;
    }

    /** Ответ диагностического GET_ANGLE; rawHex сохраняет неизвестную схему прошивки. */
    public static final class GimbalAngle {
        public int responseCode;
        public Integer grf;
        public Float roll;
        public Float pitch;
        public Float yaw;
        public String rawHex;
    }

    /** Только читает позу гимбала, не посылает команду движения или задания угла. */
    public void fetchGimbalAngle(final Callback<GimbalAngle> callback) {
        run(ProtoCodes.GIMBAL_CONTROL, Messages.gimbalGetAngle(),
                settings.getRequestTimeoutMs(), new ValueReader<GimbalAngle>() {
                    @Override
                    public GimbalAngle read(Ucd2.Frame frame) {
                        return parseGimbalAngle(frame);
                    }
                }, callback);
    }

    /**
     * Экспериментальный SET_ANGLE. Вызывается только отдельным ручным экраном, никогда
     * планировщиком панорамы; ограничения и безопасную величину шага проверяет UI.
     */
    public void setGimbalAngle(final float roll, final float pitch, final float yaw,
                               final Callback<GimbalAngle> callback) {
        run(ProtoCodes.GIMBAL_CONTROL, Messages.gimbalSetAngle(roll, pitch, yaw),
                settings.getRequestTimeoutMs(), new ValueReader<GimbalAngle>() {
                    @Override
                    public GimbalAngle read(Ucd2.Frame frame) {
                        return parseGimbalAngle(frame);
                    }
                }, callback);
    }

    /**
     * Синхронно отправляет один абсолютный SET_ANGLE и возвращает ответ камеры. Используется
     * контроллером перемещения панорамы из рабочего потока; отдельного потока команд движения
     * при этом нет, поэтому SET_ANGLE и GET_ANGLE никогда не конкурируют между собой.
     */
    public GimbalAngle setGimbalAngleBlocking(float roll, float pitch, float yaw,
                                               long timeoutMs) throws Exception {
        Ucd2.Frame frame = requestBlocking(ProtoCodes.GIMBAL_CONTROL,
                Messages.gimbalSetAngle(roll, pitch, yaw), timeoutMs);
        return parseGimbalAngle(frame);
    }

    /** Синхронно читает фактический угол (GET_ANGLE) из рабочего потока панорамы. */
    public GimbalAngle fetchGimbalAngleBlocking(long timeoutMs) throws Exception {
        Ucd2.Frame frame = requestBlocking(ProtoCodes.GIMBAL_CONTROL,
                Messages.gimbalGetAngle(), timeoutMs);
        return parseGimbalAngle(frame);
    }

    /**
     * Ограниченно ждёт синхронную команду камеры и сохраняет тип ошибки транспорта, чтобы
     * GET_ANGLE мог отличить отсутствие ответа от ошибочного ответа камеры.
     */
    private Ucd2.Frame requestBlocking(int code, byte[] payload, long timeoutMs) throws Exception {
        CompletableFuture<Ucd2.Frame> future = connection.request(code, payload, timeoutMs);
        try {
            return future.get(Math.max(1L, timeoutMs) + 500L, TimeUnit.MILLISECONDS);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw error;
        } catch (InterruptedException error) {
            future.cancel(false);
            throw error;
        } catch (TimeoutException error) {
            // Таймаут соединения может задержаться из-за занятого планировщика; отменяем
            // запрос явно. Новый requestId изолирует любой поздний ответ от следующего запроса.
            future.cancel(false);
            throw error;
        }
    }

    private static GimbalAngle parseGimbalAngle(Ucd2.Frame frame) {
        Messages.GimbalAngleResponse response = Messages.gimbalAngleResponse(frame.payload);
        GimbalAngle angle = new GimbalAngle();
        angle.responseCode = frame.code;
        angle.grf = response.grf;
        angle.roll = response.roll;
        angle.pitch = response.pitch;
        angle.yaw = response.yaw;
        angle.rawHex = response.rawHex;
        return angle;
    }

    public void fetchCameraInfo(final Callback<CameraInfo> callback) {
        run(ProtoCodes.GET_OPTIONS,
                Messages.getOptions(ProtoCodes.OptionType.CAMERA_TYPE,
                        ProtoCodes.OptionType.SERIAL_NUMBER,
                        ProtoCodes.OptionType.FIRMWARE_REVISION),
                settings.getRequestTimeoutMs(), new ValueReader<CameraInfo>() {
                    @Override
                    public CameraInfo read(Ucd2.Frame frame) {
                        Proto.Reader r = new Proto.Reader(Messages.optionsValue(frame.payload));
                        CameraInfo info = new CameraInfo();
                        info.model = r.stringOrNull(ProtoCodes.OptionsField.CAMERA_TYPE);
                        info.serial = r.stringOrNull(ProtoCodes.OptionsField.SERIAL_NUMBER);
                        info.firmware = r.stringOrNull(ProtoCodes.OptionsField.FIRMWARE_REVISION);
                        return info;
                    }
                }, callback);
    }

    public void fetchStatus(final Callback<CameraStatus> callback) {
        run(ProtoCodes.GET_OPTIONS,
                Messages.getOptions(ProtoCodes.OptionType.BATTERY_STATUS,
                        ProtoCodes.OptionType.STORAGE_STATE),
                settings.getRequestTimeoutMs(), new ValueReader<CameraStatus>() {
                    @Override
                    public CameraStatus read(Ucd2.Frame frame) {
                        Proto.Reader r = new Proto.Reader(Messages.optionsValue(frame.payload));
                        CameraStatus status = new CameraStatus();
                        Integer level = r.intOrNull(ProtoCodes.OptionsField.BATTERY_STATUS,
                                ProtoCodes.BatteryField.BATTERY_LEVEL);
                        Integer scale = r.intOrNull(ProtoCodes.OptionsField.BATTERY_STATUS,
                                ProtoCodes.BatteryField.BATTERY_SCALE);
                        if (level != null) {
                            int full = (scale == null || scale <= 0) ? 100 : scale;
                            status.batteryPercent = Math.max(0, Math.min(100,
                                    Math.round(level * 100f / full)));
                        }
                        status.freeSpaceBytes = r.longOrNull(ProtoCodes.OptionsField.STORAGE_STATE,
                                ProtoCodes.StorageField.FREE_SPACE);
                        status.totalSpaceBytes = r.longOrNull(ProtoCodes.OptionsField.STORAGE_STATE,
                                ProtoCodes.StorageField.TOTAL_SPACE);
                        return status;
                    }
                }, callback);
    }

    /** Читает текущее состояние съёмки, чтобы определить, когда камера снова свободна. */
    public void fetchCaptureState(final Callback<Integer> callback) {
        run(ProtoCodes.GET_CURRENT_CAPTURE_STATUS, new byte[0], settings.getRequestTimeoutMs(),
                new ValueReader<Integer>() {
                    @Override
                    public Integer read(Ucd2.Frame frame) {
                        return Messages.captureState(frame.payload, true);
                    }
                }, callback);
    }

    // ---- Съёмка ----

    /** Одиночный снимок. Ответ приходит после принятия команды камерой, файл записывается позже. */
    public void takePicture(final Callback<String> callback) {
        run(ProtoCodes.TAKE_PICTURE,
                Messages.takePicture(ProtoCodes.TakePictureMode.NORMAL),
                settings.getRequestTimeoutMs() + 9000L, new ValueReader<String>() {
                    @Override
                    public String read(Ucd2.Frame frame) {
                        return Messages.photoUri(frame.payload);
                    }
                }, callback);
    }

    /**
     * Съёмка встроенной панорамы: камера должна быть уже переведена в режим панорамы,
     * а сообщение должно содержать isInstaPanoEnabled=true.
     */
    public void takePicturePano(final Callback<String> callback) {
        run(ProtoCodes.TAKE_PICTURE,
                Messages.takePicturePano(),
                settings.getRequestTimeoutMs() + 9000L, new ValueReader<String>() {
                    @Override
                    public String read(Ucd2.Frame frame) {
                        return Messages.photoUri(frame.payload);
                    }
                }, callback);
    }

    /**
     * Запускает предпросмотр в реальном времени командой START_LIVE_STREAM.
     *
     * Перед START текущая реализация пытается отправить SET_ACCESS_CAMERA_FILE_STATE
     * с LIVE_VIEW=5. Влияние этой предварительной команды зависит от прошивки и состояния
     * камеры и не подтверждено этим методом. Успешный ответ START также не гарантирует
     * поступление видео: наличие первого кадра проверяет вызывающий код.
     */
    public void enterLiveView(final Callback<Boolean> callback) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                // Объявление состояния отправляется до START; ожидание ответа сохраняет
                // порядок запросов; отказ не блокирует запуск видеопотока TCP.
                try {
                    connection.request(ProtoCodes.SET_ACCESS_CAMERA_FILE_STATE,
                            Messages.setAccessCameraFileState(5),
                            settings.getRequestTimeoutMs()).get();
                } catch (Throwable ignored) {
                    // Старая прошивка может не знать эту команду — START всё равно будет отправлена.
                }
                try {
                    connection.request(ProtoCodes.START_LIVE_STREAM,
                            Messages.startLiveStream(),
                            settings.getRequestTimeoutMs()).get();
                } catch (final Exception e) {
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onError(describeError(e));
                        }
                    });
                    return;
                }
                final boolean result = true;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onResult(result);
                    }
                });
            }
        });
    }

    /**
     * Синхронно пытается восстановить зависшую цепочку захвата.
     *
     * После ответа или таймаута обеих команд вызывающий код обязан отдельно запросить статус
     * и не продолжать съёмку, пока камера явно не сообщит idle. В панораме вызывается только
     * из рабочего потока, не из UI.
     */
    public void recoverFromStuckCapture() {
        try {
            requestBlocking(ProtoCodes.SET_ACCESS_CAMERA_FILE_STATE,
                    Messages.setAccessCameraFileState(5), settings.getRequestTimeoutMs());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return;
        } catch (Exception ignored) {
            // Старая прошивка может не знать эту команду; всё равно пробуем START.
        }
        try {
            requestBlocking(ProtoCodes.START_LIVE_STREAM,
                    Messages.startLiveStream(), settings.getRequestTimeoutMs());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // Ответ START не гарантирует, что поток запущен; статус захвата читается отдельно.
        }
    }

    /** Занята ли камера съёмкой прямо сейчас (короткий запрос, не блокирует надолго). */
    public boolean isCaptureStuck() {
        try {
            Ucd2.Frame frame = requestBlocking(ProtoCodes.GET_CURRENT_CAPTURE_STATUS,
                    new byte[0], 2500L);
            if (frame.code != ProtoCodes.RESPONSE_OK) {
                return true;
            }
            Integer state = Messages.captureStateOrNull(frame.payload, true);
            return state == null || ProtoCodes.CaptureState.isBusy(state);
        } catch (Exception e) {
            // Нет ответа или неполный статус — не считаем камеру свободной.
            return true;
        }
    }

    /** Живо ли управляющее соединение: на мёртвом сокете команды не уходят. */
    public boolean isConnected() {
        return connection.isConnected();
    }

    /** Сеть, к которой привязан сокет: нужна для переподключения. */
    private android.net.Network boundNetwork;

    public void setBoundNetwork(android.net.Network network) {
        this.boundNetwork = network;
    }

    /**
     * Переподключается к камере после обрыва.
     *
     * Камера рвёт управляющий TCP во время съёмки — это известное поведение Luna
     * (в Ripwords используется автоматическое переподключение с увеличивающимися интервалами). Переподключаемся на ту же сеть,
     * что была при первом подключении, иначе Android уйдёт в мобильную сеть.
     *
     * @return true, если сокет снова открыт
     */
    public boolean reconnect() {
        try {
            connection.connect(settings.getHost(), settings.getPort(), boundNetwork, 6000L);
            return connection.isConnected();
        } catch (Exception e) {
            return false;
        }
    }

    /** Объявляет LIVE_VIEW, запускает видеопоток TCP; наличие кадра проверяется отдельно. */
    public void announceLiveView() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    connection.request(ProtoCodes.SET_ACCESS_CAMERA_FILE_STATE,
                            Messages.setAccessCameraFileState(5),
                            settings.getRequestTimeoutMs()).get();
                } catch (Throwable ignored) {
                    // Старая прошивка может не знать эту команду — START всё равно будет отправлена.
                }
                try {
                    connection.request(ProtoCodes.START_LIVE_STREAM,
                            Messages.startLiveStream(),
                            settings.getRequestTimeoutMs()).get();
                } catch (Throwable ignored) {
                    // Ответ START не гарантирует поступление кадра; повторная команда служит страховкой.
                }
            }
        });
    }

    /**
     * Повторно отправляет объявление LIVE_VIEW и START без предварительного STOP.
     * Используется для попытки восстановления; фактическое возобновление видеокадров
     * и управления гимбалом этим методом не подтверждается.
     */
    public void restartLiveView() {
        io.execute(new Runnable() {
            @Override
            public void run() {
                // Сначала отправляем LIVE_VIEW, затем START. STOP не отправляем,
                // чтобы не прерывать уже работающий стрим; результат по кадрам проверяется отдельно.
                try {
                    connection.request(ProtoCodes.SET_ACCESS_CAMERA_FILE_STATE,
                            Messages.setAccessCameraFileState(5),
                            settings.getRequestTimeoutMs()).get();
                } catch (Throwable ignored) {
                    // Старая прошивка может не знать эту команду.
                }
                try {
                    connection.request(ProtoCodes.START_LIVE_STREAM,
                            Messages.startLiveStream(),
                            settings.getRequestTimeoutMs()).get();
                } catch (final Exception e) {
                    // Ответ START не означает, что видеопоток запущен; команды гимбала
                    // отправляются на каждом движении, и стрим вернётся
                }
            }
        });
    }

    /**
     * Отправляет SET_OPTIONS для photo_sub_mode.
     *
     * SINGLE (0) — обычный одиночный кадр; в этой версии используется для съёмки планов.
     * INSTA_PANO (8) включает отдельный встроенный режим камеры; приложение его не вызывает.
     * Значение обратного вызова типа Boolean означает только, что пришёл ответ, а не что состояние было прочитано
     * обратно и независимо подтверждено.
     */
    public void setPhotoSubMode(final int subMode, final Callback<Boolean> callback) {
        run(ProtoCodes.SET_OPTIONS,
                Messages.setPhotoSubMode(subMode),
                settings.getRequestTimeoutMs(), new ValueReader<Boolean>() {
                    @Override
                    public Boolean read(Ucd2.Frame frame) {
                        return Boolean.TRUE;
                    }
                }, callback);
    }

    /**
     * Ожидает, пока камера освободится после записи принятого кадра.
     *
     * Ответ TAKE_PICTURE приходит раньше завершения записи файла. Время записи зависит
     * от режима и настроек камеры; перед следующим кадром нужно отдельно дождаться
     * завершения захвата, иначе кадр может быть потерян.
     */
    public void awaitCaptureIdle(final long timeoutMs, final Callback<Boolean> callback) {
        io.execute(new Runnable() {
            @Override
            public void run() {
                long deadline = System.currentTimeMillis() + timeoutMs;
                while (System.currentTimeMillis() < deadline) {
                    if (!connection.isConnected()) {
                        postBoolean(callback, false);
                        return;
                    }
                    final boolean[] idle = new boolean[]{false};
                    try {
                        // Между запросами оставляем паузу 1500 мс, а не 500: снимок 48 МП
                        // пишется несколько секунд, и частые проверки статуса конкурируют
                        // с записью — камера не справляется и рвёт сессию.
                        Ucd2.Frame frame = requestBlocking(
                                ProtoCodes.GET_CURRENT_CAPTURE_STATUS, new byte[0], 2500L);
                        Integer state = Messages.captureStateOrNull(frame.payload, true);
                        idle[0] = frame.code == ProtoCodes.RESPONSE_OK && state != null
                                && !ProtoCodes.CaptureState.isBusy(state);
                    } catch (Exception e) {
                        // Таймаут статуса — не повод считать камеру свободной: она может
                        // писать файл. Продолжаем ждать до общего дедлайна.
                        idle[0] = false;
                    }
                    if (idle[0]) {
                        postBoolean(callback, true);
                        return;
                    }
                    try {
                        Thread.sleep(1500L);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                postBoolean(callback, false);
            }
        });
    }

    private void postBoolean(final Callback<Boolean> callback, final boolean value) {
        main.post(new Runnable() {
            @Override
            public void run() {
                callback.onResult(value);
            }
        });
    }

    // ---- Параметры фотографии ----

    /** Читает перечисленные типы PhotographyOptions и возвращает вложенное сообщение protobuf. */
    public void fetchPhotographyOptions(final int functionMode, final int[] types,
                                        final Callback<byte[]> callback) {
        run(ProtoCodes.GET_PHOTOGRAPHY_OPTIONS,
                Messages.getPhotographyOptions(functionMode, types),
                settings.getRequestTimeoutMs(), new ValueReader<byte[]>() {
                    @Override
                    public byte[] read(Ucd2.Frame frame) {
                        return Messages.photographyOptionsValue(frame.payload);
                    }
                }, callback);
    }

    /** Записывает перечисленные параметры. Фактическое применение проверять отдельным GET. */
    public void setPhotographyOptions(final int functionMode, final int[] types,
                                      final byte[] values, final Callback<Boolean> callback) {
        run(ProtoCodes.SET_PHOTOGRAPHY_OPTIONS,
                Messages.setPhotographyOptions(functionMode, types, values),
                settings.getRequestTimeoutMs(), new ValueReader<Boolean>() {
                    @Override
                    public Boolean read(Ucd2.Frame frame) {
                        return frame.code == ProtoCodes.RESPONSE_OK;
                    }
                }, callback);
    }

    // ---- Гимбал ----

    /** Движение с заданной скоростью: panPercent и tiltPercent находятся в диапазоне от −1 до +1. */
    public boolean gimbalVelocity(float panPercent, float tiltPercent) {
        float pan = clamp(panPercent, -1f, 1f);
        float tilt = clamp(tiltPercent, -1f, 1f);
        if (settings.isInvertPan()) {
            pan = -pan;
        }
        if (settings.isInvertTilt()) {
            tilt = -tilt;
        }
        return connection.fire(ProtoCodes.GIMBAL_CONTROL,
                Messages.gimbalMove(Math.round(pan * 100f), Math.round(tilt * 100f)));
    }

    /** Experimental range-sweep MOVE matching the extra field observed in Insta360 app traffic. */
    public boolean gimbalRangeVelocity(int panUnits, int tiltUnits) {
        int pan = Math.max(-100, Math.min(100, panUnits));
        int tilt = Math.max(-100, Math.min(100, tiltUnits));
        return connection.fire(ProtoCodes.GIMBAL_CONTROL,
                Messages.gimbalMoveWithOfficialFlag(pan, tilt));
    }

    /** Stop MOVE sweep with the same observed official-app field, repeated to avoid packet loss. */
    public void gimbalRangeStop() {
        for (int i = 0; i < 4; i++) {
            connection.fire(ProtoCodes.GIMBAL_CONTROL,
                    Messages.gimbalMoveWithOfficialFlag(0, 0));
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /** Останавливает гимбал: нулевой вектор отправляется несколько раз, чтобы компенсировать возможную потерю пакета. */
    public void gimbalStop() {
        for (int i = 0; i < 4; i++) {
            connection.fire(ProtoCodes.GIMBAL_CONTROL, Messages.gimbalMove(0, 0));
            try {
                Thread.sleep(25L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    public void gimbalAction(final int action, final Callback<Boolean> callback) {
        run(ProtoCodes.GIMBAL_CONTROL, Messages.gimbalAction(action),
                settings.getRequestTimeoutMs(), new ValueReader<Boolean>() {
                    @Override
                    public Boolean read(Ucd2.Frame frame) {
                        return Boolean.TRUE;
                    }
                }, callback);
    }

    /**
     * Задаёт аппаратный уровень скорости гимбала. Ответ протокола не является чтением
     * фактического уровня; в штатной панораме запрашивается уровень 3.
     */
    public void setGimbalSpeed(final int level, final Callback<Boolean> callback) {
        run(ProtoCodes.SET_PHOTOGRAPHY_OPTIONS, Messages.setGimbalSpeed(level),
                settings.getRequestTimeoutMs(), new ValueReader<Boolean>() {
                    @Override
                    public Boolean read(Ucd2.Frame frame) {
                        return Boolean.TRUE;
                    }
                }, callback);
    }

    // ---- Файлы ----

    public static final class FilePage {
        public String[] uris;
        public Integer total;
    }

    public void getFileList(final int mediaType, final int start, final int limit,
                            final Callback<FilePage> callback) {
        run(ProtoCodes.GET_FILE_LIST, Messages.getFileList(mediaType, start, limit),
                settings.getRequestTimeoutMs() + 6000L, new ValueReader<FilePage>() {
                    @Override
                    public FilePage read(Ucd2.Frame frame) {
                        FilePage page = new FilePage();
                        page.uris = Messages.fileListUris(frame.payload);
                        page.total = Messages.fileListTotal(frame.payload);
                        return page;
                    }
                }, callback);
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
