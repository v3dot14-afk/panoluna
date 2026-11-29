package com.panoluna.app.camera;

import com.panoluna.app.data.Settings;

/**
 * Управление гимбалом Luna Ultra вектором скорости и, в экспериментальном режиме,
 * обратной связью по фактическому углу, читаемому через GET_ANGLE.
 *
 * Обычный {@link #driveTo} оценивает координаты интегрированием скоростей (dead reckoning).
 * {@link #driveToMeasured} использует тот же проверенный вектор MOVE, но корректирует его
 * по фактическим yaw/pitch с камеры и не считает точку достигнутой без показаний датчика.
 *
 * Вектор сохраняется до команды остановки; после неудачной отправки позиция не интегрируется.
 * Команды движения выполняются планировщиком панорамы, отдельного джойстика в интерфейсе нет.
 */
public final class Gimbal {

    /**
     * Самая быстрая команда гимбала — НЕ 100, а 90.
     *
     * Измерено на Luna Ultra (apatassini, GimbalCalibration.kt): команда 100 даёт ~11 °/с,
     * а 90 — 57 °/с по горизонтали и 41 °/с по вертикали. прошивка обрабатывает значение 100
     * по-своему, и просить «на максимум», отправляя 100, значит ехать ВЧЕТВЕРО медленнее.
     * Отсюда и 39 секунд на первый кадр вместо ~1 секунды.
     */
    public static final float FASTEST_SPEED = 0.90f;

    /**
     * Скорость, которую реально даёт FASTEST_SPEED: по ней считаем оценку позиции.
     * Раньше считали 30°/с при команде 100 — вдвое оптимистичнее правды (11°/с).
     */
    private static final float PAN_DEG_PER_SEC = 57f;
    private static final float TILT_DEG_PER_SEC = 41f;

    public interface Callback {
        void onDone(boolean reached);
    }

    private final Settings settings;
    private final Object lock = new Object();

    private float estimatedPan;
    private float estimatedTilt;
    private float panVelocity;
    private float tiltVelocity;
    private long lastIntegrationMs;
    private boolean moving;

    public Gimbal(Settings settings) {
        this.settings = settings;
    }

    /** Нулевая точка гимбала — направление камеры при первой команде. */
    public void resetPosition(float pan, float tilt) {
        synchronized (lock) {
            estimatedPan = pan;
            estimatedTilt = tilt;
            lastIntegrationMs = System.currentTimeMillis();
        }
    }

    public float getPan() {
        synchronized (lock) {
            return estimatedPan;
        }
    }

    public float getTilt() {
        synchronized (lock) {
            return estimatedTilt;
        }
    }

    public boolean isMoving() {
        synchronized (lock) {
            return moving;
        }
    }

    /**
     * Отправляет вектор скорости и интегрирует движение ТОЛЬКО если он реально ушёл.
     *
     * Раньше оценка интегрировала команду всегда. При оборванном соединении
     * fire() возвращает false, камера вектор не получает, а оценка всё равно
     * «докручивает» позицию — и driveTo отрапортует «достиг точки», хотя гимбал
     * не сдвинулся. Именно так панорама «проходила» точки при мёртвой сессии.
     *
     * @return true, если команда действительно отправлена
     */
    public boolean setVelocity(float pan, float tilt, CameraClient client) {
        float clampedPan = clamp(pan, -1f, 1f);
        float clampedTilt = clamp(tilt, -1f, 1f);
        boolean sent = client.gimbalVelocity(clampedPan, clampedTilt);
        synchronized (lock) {
            integrateLocked();
            if (!sent) {
                // Команда не ушла: двигаться нечему, оценку не трогаем.
                panVelocity = 0f;
                tiltVelocity = 0f;
                moving = false;
                lastIntegrationMs = System.currentTimeMillis();
                return false;
            }
            panVelocity = clampedPan;
            tiltVelocity = clampedTilt;
            moving = panVelocity != 0f || tiltVelocity != 0f;
            if (moving) {
                lastIntegrationMs = System.currentTimeMillis();
            }
        }
        return true;
    }

    public void stop(CameraClient client) {
        synchronized (lock) {
            integrateLocked();
            panVelocity = 0f;
            tiltVelocity = 0f;
            moving = false;
        }
        client.gimbalStop();
    }

    /** Обновляет оценку положения с учётом прошедшего времени. Вызывать периодически. */
    public void tick() {
        synchronized (lock) {
            integrateLocked();
        }
    }

    private void integrateLocked() {
        long now = System.currentTimeMillis();
        long elapsed = now - lastIntegrationMs;
        if (elapsed <= 0 || !moving) {
            lastIntegrationMs = now;
            return;
        }
        float seconds = elapsed / 1000f;
        estimatedPan += panVelocity * panSpeedDegPerSec() * seconds;
        estimatedTilt += tiltVelocity * tiltSpeedDegPerSec() * seconds;
        lastIntegrationMs = now;
    }

    /**
     * Скорость при ЕДИНИЧНОМ нормированном векторе (1.0), то есть при команде 100.
     *
     * Замер на реальной Luna Ultra: команда 90 даёт 57 °/с pan и 41 °/с tilt. Единичный
     * вектор соответствует команде 100, поэтому пересчитываем: 57 / 0.9 = 63.3 °/с.
     * Тогда при команде 90 (нормированный вектор 0.9) интегрирование даст ровно 57 °/с —
     * оценка позиции перестаёт врать, и driveTo не «доезжает» раньше времени.
     * settings.getPanScale() — поправка под конкретный экземпляр.
     */
    public float panSpeedDegPerSec() {
        return (PAN_DEG_PER_SEC / FASTEST_SPEED) * settings.getPanScale();
    }

    public float tiltSpeedDegPerSec() {
        return (TILT_DEG_PER_SEC / FASTEST_SPEED) * settings.getTiltScale();
    }

    /**
     * Перемещает гимбал к заданному углу по оценке положения. Метод блокирующий: вызывать
     * его следует из рабочего потока.
     *
     * Управление пропорциональное оставшемуся расстоянию: чем ближе цель, тем ниже скорость,
     * чтобы не проскочить её. Если камера отклоняет команду (упор или перегрев), по таймауту
     * управление всё равно продолжается и выполняется снимок: лучше смазанный кадр, чем
     * остановленная панорама.
     */
    public void driveTo(float targetPan, float targetTilt, long timeoutMs, CameraClient client,
                        Callback callback) {
        long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
        boolean reached = false;
        int moveTicks = 0;
        while (System.currentTimeMillis() < deadline) {
            synchronized (lock) {
                integrateLocked();
            }
            float panDelta = normalize(targetPan - getPan());
            float tiltDelta = normalize(targetTilt - getTilt());
            // Допуск 3°: при опросе каждые 40 мс и 57 °/с гимбал проходит ~2.3° за тик,
            // поэтому 1.2° он гарантированно проскакивал и дёргался вокруг цели.
            if (Math.abs(panDelta) < 3f && Math.abs(tiltDelta) < 3f) {
                reached = true;
                break;
            }
            float panCommand = clamp(panDelta / 25f, -FASTEST_SPEED, FASTEST_SPEED);
            float tiltCommand = clamp(tiltDelta / 25f, -FASTEST_SPEED, FASTEST_SPEED);
            if (Math.abs(panCommand) < 0.08f && Math.abs(tiltCommand) < 0.08f) {
                // Ниже этого порога двигатель не запускается, поэтому задаётся минимальная скорость.
                panCommand = panCommand == 0f ? 0f : (panCommand > 0f ? 0.08f : -0.08f);
                tiltCommand = tiltCommand == 0f ? 0f : (tiltCommand > 0f ? 0.08f : -0.08f);
            }
            if (moveTicks == 0) {
                logSend(panCommand, tiltCommand);
            }
            boolean sent = setVelocity(panCommand, tiltCommand, client);
            moveTicks++;
            if (!sent) {
                // Соединение мертво: команды не уходят. Нет смысла ждать 20 секунд,
                // молотя в мёртвый сокет — сдаёмся сразу, и панорама сообщит об ошибке.
                stop(client);
                callback.onDone(false);
                return;
            }
            try {
                Thread.sleep(40L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        stop(client);
        callback.onDone(reached);
    }

    /**
     * Замкнутое управление: повторяет MOVE и на каждом шаге корректирует вектор по
     * фактическим yaw/pitch из GET_ANGLE. Недостижимая или неподвижная цель завершается
     * ошибкой; вызывающий код в этом режиме не должен снимать кадр по расчётной позиции.
     */
    public void driveToMeasured(float targetPan, float targetTilt, float tiltToleranceDeg,
                                long timeoutMs, CameraClient client, Callback callback) {
        final float panToleranceDeg = 1.25f;
        final float safeTiltToleranceDeg = clamp(tiltToleranceDeg, 1.25f,
                PanoPlan.LOWER_ROW_TILT_EFFECTIVE_TOLERANCE_DEG);
        final long requestTimeoutMs = Math.min(1800L,
                Math.max(600L, settings.getRequestTimeoutMs()));
        final long deadline = System.currentTimeMillis() + Math.max(500L, timeoutMs);
        long panMotionAt = System.currentTimeMillis();
        long tiltMotionAt = panMotionAt;
        float previousYaw = Float.NaN;
        float previousPitch = Float.NaN;
        float actualYaw = Float.NaN;
        float actualPitch = Float.NaN;
        int grf = -1;
        int stablePolls = 0;
        boolean stopSent = false;
        boolean firstVectorLogged = false;
        boolean reached = false;
        String failure = "таймаут движения";

        try {
            while (System.currentTimeMillis() < deadline) {
                CameraClient.GimbalAngle angle;
                try {
                    angle = client.fetchGimbalAngleBlocking(requestTimeoutMs);
                } catch (Exception firstReadError) {
                    // Остановить последний MOVE перед единственной безопасной повторной попыткой.
                    client.gimbalStop();
                    Thread.sleep(120L);
                    angle = client.fetchGimbalAngleBlocking(requestTimeoutMs);
                }
                if (angle.yaw == null || angle.pitch == null || angle.grf == null
                        || Float.isNaN(angle.yaw) || Float.isInfinite(angle.yaw)
                        || Float.isNaN(angle.pitch) || Float.isInfinite(angle.pitch)) {
                    failure = "GET_ANGLE вернул неполные/некорректные координаты";
                    break;
                }
                actualYaw = angle.yaw;
                actualPitch = angle.pitch;
                grf = angle.grf;
                resetPosition(actualYaw, actualPitch);

                float panError = normalize(targetPan - actualYaw);
                float tiltError = targetTilt - actualPitch;
                float absPanError = Math.abs(panError);
                float absTiltError = Math.abs(tiltError);
                long now = System.currentTimeMillis();

                if (absPanError <= panToleranceDeg && absTiltError <= safeTiltToleranceDeg) {
                    if (!stopSent) {
                        client.gimbalStop();
                        stopSent = true;
                    }
                    if (grf == 0) {
                        stablePolls++;
                        if (stablePolls >= 2) {
                            reached = true;
                            failure = "";
                            break;
                        }
                    } else {
                        stablePolls = 0;
                    }
                    Thread.sleep(80L);
                    continue;
                }
                stablePolls = 0;
                stopSent = false;

                if (!Float.isNaN(previousYaw)
                        && Math.abs(normalize(actualYaw - previousYaw)) > 0.25f) {
                    panMotionAt = now;
                }
                if (!Float.isNaN(previousPitch)
                        && Math.abs(actualPitch - previousPitch) > 0.25f) {
                    tiltMotionAt = now;
                }
                previousYaw = actualYaw;
                previousPitch = actualPitch;
                if (absPanError > panToleranceDeg && now - panMotionAt > 1800L) {
                    failure = "pan не меняется; цель может быть недостижима";
                    break;
                }
                if (absTiltError > safeTiltToleranceDeg && now - tiltMotionAt > 1800L) {
                    failure = "tilt не меняется; цель может быть недостижима";
                    break;
                }

                float panCommand = absPanError <= panToleranceDeg ? 0f
                        : clamp(panError / 25f, -FASTEST_SPEED, FASTEST_SPEED);
                float tiltCommand = absTiltError <= safeTiltToleranceDeg ? 0f
                        : clamp(tiltError / 25f, -FASTEST_SPEED, FASTEST_SPEED);
                if (Math.abs(panCommand) < 0.08f && absPanError > panToleranceDeg) {
                    panCommand = panError > 0f ? 0.08f : -0.08f;
                }
                if (Math.abs(tiltCommand) < 0.08f && absTiltError > safeTiltToleranceDeg) {
                    tiltCommand = tiltError > 0f ? 0.08f : -0.08f;
                }
                if (!client.gimbalVelocity(panCommand, tiltCommand)) {
                    failure = "не удалось отправить MOVE";
                    break;
                }
                if (!firstVectorLogged) {
                    logSend(panCommand, tiltCommand);
                    firstVectorLogged = true;
                }
                Thread.sleep(70L);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            failure = "управление прервано";
        } catch (Exception e) {
            String message = e.getMessage();
            failure = "ошибка GET_ANGLE: " + (message == null ? e.getClass().getSimpleName() : message);
        } finally {
            client.gimbalStop();
            if (!Float.isNaN(actualYaw) && !Float.isNaN(actualPitch)) {
                resetPosition(actualYaw, actualPitch);
            }
        }

        if (listener != null) {
            listener.onGimbalAngle("GET_ANGLE цель pan " + round(targetPan) + " tilt "
                    + round(targetTilt) + " (допуск pan ±" + round(panToleranceDeg)
                    + ", tilt ±" + round(safeTiltToleranceDeg) + "); факт yaw " + round(actualYaw) + " pitch "
                    + round(actualPitch) + " grf=" + grf
                    + (reached ? " — достигнута" : " — НЕ достигнута: " + failure));
        }
        callback.onDone(reached);
    }

    private static String round(float value) {
        return Float.isNaN(value) ? "--" : String.format(java.util.Locale.US, "%.2f°", value);
    }

    /**
     * Сообщает в отладочный канал первый вектор движения: если камера не двигается,
     * по нему видно, дошли ли команды до гимбала и с какими значениями.
     */
    private void logSend(float panCommand, float tiltCommand) {
        if (listener == null) {
            return;
        }
        listener.onGimbalCommand(Math.round(panCommand * 100f), Math.round(tiltCommand * 100f),
                Math.round(panSpeedDegPerSec()), Math.round(tiltSpeedDegPerSec()));
    }

    /** Слушатель отладочных событий гимбала (для экранного лога). */
    public interface LogListener {
        void onGimbalCommand(int panPercent, int tiltPercent, int panDegPerSec, int tiltDegPerSec);

        void onGimbalAngle(String message);
    }

    private LogListener listener;

    public void setLogListener(LogListener listener) {
        this.listener = listener;
    }

    /** Angolo normalizzato in -180..+180. */
    public static float normalize(float degrees) {
        float value = degrees % 360f;
        if (value > 180f) {
            value -= 360f;
        }
        if (value < -180f) {
            value += 360f;
        }
        return value;
    }

    private static float clamp(float value, float min, float max) {
        return value < min ? min : (value > max ? max : value);
    }
}
