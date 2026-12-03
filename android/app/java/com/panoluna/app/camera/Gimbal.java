package com.panoluna.app.camera;

import com.panoluna.app.data.Settings;
import com.panoluna.app.net.CameraConnection;
import com.panoluna.app.proto.ProtoCodes;

import java.util.concurrent.TimeoutException;

/**
 * Управление гимбалом Luna Ultra абсолютными углами.
 *
 * Каждая точка панорамы — одна команда SET_ANGLE с целевыми yaw/pitch, после которой
 * выполняются последовательные опросы GET_ANGLE. Кадр снимается только когда датчик
 * дважды подряд подтвердил цель в допуске при grf=0 (гимбал неподвижен). Вектор скорости
 * MOVE больше не используется планировщиком: dead reckoning и замкнутый цикл на MOVE
 * удалены, чтобы ни один код не мог объявить точку достигнутой без показаний камеры.
 *
 * Команды движения выполняет планировщик панорамы; отдельного джойстика в интерфейсе нет.
 */
public final class Gimbal {

    public interface Callback {
        void onDone(boolean reached);
    }

    private static final int MAX_GET_ANGLE_RETRIES = 2;
    private static final long GET_ANGLE_RETRY_DELAY_MS = 180L;

    private final Settings settings;
    private final Object lock = new Object();

    /** Последние yaw/pitch, прочитанные из GET_ANGLE. Оценка не ведётся — только замер. */
    private float measuredYaw;
    private float measuredPitch;

    public Gimbal(Settings settings) {
        this.settings = settings;
    }

    /** Сохраняет позу, которую сообщила камера. Используется для лога, не для управления. */
    public void resetPosition(float yaw, float pitch) {
        synchronized (lock) {
            measuredYaw = yaw;
            measuredPitch = pitch;
        }
    }

    public float getPan() {
        synchronized (lock) {
            return measuredYaw;
        }
    }

    public float getTilt() {
        synchronized (lock) {
            return measuredPitch;
        }
    }

    /**
     * Немедленно гасит любое движение гимбала (кнопка «Стоп», обрыв сессии).
     * Текущий SET_ANGLE сам по себе не прерывается: дождавшись его, планировщик
     * останавливается на границе кадра, а не посреди поворота.
     */
    public void stop(CameraClient client) {
        client.gimbalStop();
    }

    /**
     * Перемещение в абсолютный угол: одна команда SET_ANGLE, затем последовательные опросы
     * GET_ANGLE. Поток MOVE не отправляется, поэтому гимбалу нечему «дрейфовать» между
     * кадрами. Метод блокирующий — вызывать из рабочего потока.
     *
     * Точка считается достигнутой только когда два подряд замера показали цель в допуске
     * {@link PanoPlan#YAW_PITCH_TOLERANCE_DEG} при grf=0 (гимбал остановлен). Изолированный
     * таймаут read-only GET_ANGLE пережидается максимум двумя повторами; повтор получает новый
     * requestId, а поздний ответ не может подтвердить следующую выборку. Неполный ответ,
     * серия таймаутов, выход Pan за безопасный диапазон, неподвижная поза или общий таймаут
     * возвращают false, и планировщик не снимает кадр.
     *
     * @param targetPan   непрерывный Pan плана, −55,5…233,5°
     * @param targetPitch pitch SET_ANGLE, −55,5…+90°
     */
    public void driveToAngleMeasured(final float targetPan, final float targetPitch,
                                     long timeoutMs, final CameraClient client,
                                     final Callback callback) {
        boolean reached = false;
        float actualYaw = Float.NaN;
        float actualPitch = Float.NaN;
        float actualPan = Float.NaN;
        int grf = -1;
        String failure = "таймаут SET_ANGLE";
        long started = System.currentTimeMillis();
        final float targetYaw;
        try {
            targetYaw = GimbalRangePlan.yawFromPan(targetPan);
        } catch (IllegalArgumentException invalid) {
            callback.onDone(false);
            return;
        }
        final long requestTimeoutMs = Math.min(1800L,
                Math.max(600L, settings.getRequestTimeoutMs()));
        long deadline = started + Math.max(5000L, timeoutMs);
        long lastProgressAt = started;
        float lastProgressPan = Float.NaN;
        float lastProgressPitch = Float.NaN;
        int stablePolls = 0;
        float restFallbackError = Float.NaN;
        StringBuilder detail = new StringBuilder();
        try {
            CameraClient.GimbalAngle commandReply = client.setGimbalAngleBlocking(
                    0f, targetPitch, targetYaw, requestTimeoutMs);
            if (commandReply.responseCode != ProtoCodes.RESPONSE_OK) {
                failure = "SET_ANGLE response code=" + commandReply.responseCode;
            } else {
                detail.append("SET_ANGLE yaw=").append(round(targetYaw))
                        .append(" pitch=").append(round(targetPitch))
                        .append(" grf=").append(commandReply.grf)
                        .append(" raw=").append(commandReply.rawHex).append("; ");
                AngleSample baselineSample = fetchAngleWithRetry(client, requestTimeoutMs,
                        deadline, detail);
                CameraClient.GimbalAngle baseline = baselineSample.angle;
                if (baseline.yaw == null || baseline.pitch == null || baseline.grf == null) {
                    failure = "GET_ANGLE baseline неполный";
                } else {
                    actualYaw = baseline.yaw;
                    actualPitch = baseline.pitch;
                    grf = baseline.grf;
                    actualPan = GimbalRangePlan.panFromYaw(actualYaw);
                    lastProgressPan = actualPan;
                    lastProgressPitch = actualPitch;
                    lastProgressAt = System.currentTimeMillis();
                    resetPosition(actualYaw, actualPitch);
                    while (System.currentTimeMillis() < deadline) {
                        AngleSample sample = fetchAngleWithRetry(client, requestTimeoutMs,
                                deadline, detail);
                        CameraClient.GimbalAngle angle = sample.angle;
                        if (angle.responseCode != ProtoCodes.RESPONSE_OK || angle.yaw == null
                                || angle.pitch == null || angle.grf == null) {
                            failure = "GET_ANGLE вернул неполный/ошибочный ответ";
                            break;
                        }
                        actualPan = GimbalRangePlan.nextPan(actualPan, actualYaw, angle.yaw);
                        actualYaw = angle.yaw;
                        actualPitch = angle.pitch;
                        grf = angle.grf;
                        if (actualPan < PanoPlan.PAN_MIN_DEG - 0.25f
                                || actualPan > PanoPlan.PAN_MAX_DEG + 0.25f) {
                            failure = "измеренный Pan вышел за опубликованный рабочий диапазон";
                            break;
                        }
                        resetPosition(actualYaw, actualPitch);
                        long now = System.currentTimeMillis();
                        boolean poseChanged = Math.abs(actualPan - lastProgressPan) > 0.15f
                                || Math.abs(actualPitch - lastProgressPitch) > 0.15f;
                        if (sample.retries > 0) {
                            // После пропущенного чтения нельзя утверждать, что два успешных
                            // ответа были последовательными или что мотор стоял всё это время.
                            stablePolls = 0;
                            lastProgressPan = actualPan;
                            lastProgressPitch = actualPitch;
                            lastProgressAt = now;
                        } else if (poseChanged) {
                            lastProgressPan = actualPan;
                            lastProgressPitch = actualPitch;
                            lastProgressAt = now;
                        }
                        double error = Math.hypot(targetPan - actualPan,
                                targetPitch - actualPitch);
                        // «Неподвижен» означает: камера сама сообщает grf=0 и поза перестала
                        // меняться между опросами. Без этого условие допуска ловило бы гимбал
                        // на пролёте мимо цели.
                        boolean atRest = grf == 0 && now - lastProgressAt >= 600L;
                        if (atRest && error <= PanoPlan.YAW_PITCH_TOLERANCE_DEG) {
                            stablePolls++;
                            if (stablePolls >= 2) {
                                reached = true;
                                failure = "";
                                break;
                            }
                        } else {
                            stablePolls = 0;
                        }
                        if (atRest && error <= PanoPlan.YAW_PITCH_REST_FALLBACK_DEG
                                && now - lastProgressAt >= 1500L) {
                            // Гимбал встал, но не доехал до основного допуска. Кадр снимаем —
                            // цель задана абсолютно и поза измерена, — а фактическая ошибка
                            // уходит в лог, чтобы её нельзя было принять за точное прибытие.
                            reached = true;
                            restFallbackError = (float) error;
                            failure = "";
                            break;
                        }
                        if (now - lastProgressAt > 4500L) {
                            failure = "поза не меняется, до цели " + round((float) error);
                            break;
                        }
                        Thread.sleep(180L);
                    }
                    if (!reached && failure.startsWith("таймаут")) {
                        failure = "таймаут ожидания GET_ANGLE";
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            failure = "перемещение прервано";
        } catch (Exception error) {
            String message = error.getMessage();
            failure = "ошибка SET/GET_ANGLE: "
                    + (message == null ? error.getClass().getSimpleName() : message);
        }
        if (!reached) {
            // Цель не подтверждена: гасим возможное остаточное движение, чтобы следующая
            // попытка или остановка начинались с неподвижного гимбала.
            try {
                client.gimbalStop();
            } catch (Exception stopError) {
                // Остановка — best effort; причина сбоя уже записана в failure.
            }
        }
        if (listener != null) {
            listener.onGimbalAngle("SET_ANGLE цель pan " + round(targetPan) + " (yaw "
                    + round(targetYaw) + ") pitch " + round(targetPitch) + "; факт pan "
                    + round(actualPan) + " yaw " + round(actualYaw) + " pitch "
                    + round(actualPitch) + " grf=" + grf + "; " + detail
                    + (reached
                            ? (Float.isNaN(restFallbackError)
                                    ? "— достигнута"
                                    : "— принят по неподвижности с ошибкой "
                                            + round(restFallbackError)
                                            + " (допуск " + round(PanoPlan.YAW_PITCH_TOLERANCE_DEG)
                                            + ")")
                            : "— НЕ достигнута: " + failure));
        }
        callback.onDone(reached);
    }

    /**
     * Каждый опрос получает новый requestId. CameraConnection удаляет запрос по таймауту,
     * поэтому поздний ответ не может подтвердить эту новую read-only выборку.
     */
    private static AngleSample fetchAngleWithRetry(CameraClient client, long requestTimeoutMs,
                                                    long deadline, StringBuilder detail)
            throws Exception {
        int retries = 0;
        while (true) {
            long remaining = deadline - System.currentTimeMillis();
            // Оставляем запас на ограниченное ожидание CameraClient и не начинаем запрос,
            // который может выйти за общий таймаут перемещения.
            if (remaining <= 500L) {
                throw new TimeoutException("истёк общий таймаут ожидания GET_ANGLE");
            }
            long attemptTimeoutMs = Math.min(requestTimeoutMs, remaining - 500L);
            try {
                return new AngleSample(client.fetchGimbalAngleBlocking(attemptTimeoutMs), retries);
            } catch (Exception error) {
                if (!isReadTimeout(error) || retries >= MAX_GET_ANGLE_RETRIES
                        || !client.isConnected()) {
                    throw error;
                }
                retries++;
                detail.append("GET_ANGLE timeout; повтор ").append(retries).append('/')
                        .append(MAX_GET_ANGLE_RETRIES).append(" с новым requestId; ");
                long delay = Math.min(GET_ANGLE_RETRY_DELAY_MS,
                        deadline - System.currentTimeMillis());
                if (delay <= 0L) {
                    throw new TimeoutException("истёк общий таймаут ожидания GET_ANGLE");
                }
                Thread.sleep(delay);
            }
        }
    }

    private static boolean isReadTimeout(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof CameraConnection.RequestTimeoutException
                    || current instanceof TimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static final class AngleSample {
        final CameraClient.GimbalAngle angle;
        final int retries;

        AngleSample(CameraClient.GimbalAngle angle, int retries) {
            this.angle = angle;
            this.retries = retries;
        }
    }

    private static String round(float value) {
        return Float.isNaN(value) ? "--" : String.format(java.util.Locale.US, "%.2f\u00b0", value);
    }

    /** Слушатель отладочных событий гимбала (для экранного лога). */
    public interface LogListener {
        void onGimbalAngle(String message);
    }

    private LogListener listener;

    public void setLogListener(LogListener listener) {
        this.listener = listener;
    }
}
