package com.panoluna.app.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import com.panoluna.app.PanoLunaApp;
import com.panoluna.app.R;
import com.panoluna.app.camera.AngleTestPlan;
import com.panoluna.app.camera.CameraClient;
import com.panoluna.app.data.Settings;
import com.panoluna.app.proto.Messages;
import com.panoluna.app.proto.Proto;
import com.panoluna.app.proto.ProtoCodes;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.text.SimpleDateFormat;
import java.util.TimeZone;

/**
 * Ручная лаборатория параметров фото и отдельная проба SET_ANGLE.
 * Ни один setter не вызывается при открытии экрана или запуске панорамы.
 */
public final class CameraOptionsActivity extends Activity {
    private static final int PHOTO_FUNCTION_MODE = 6;
    private static final int[] PHOTO_READ_TYPES = {30, 6, 7, 35, 39, 40, 53, 63};
    private static final float MAX_ANGLE_TEST_STEP_DEG = AngleTestPlan.MAX_STEP_DEGREES;

    private PanoLunaApp app;
    private Spinner format;
    private Spinner whiteBalance;
    private Spinner color;
    private Spinner sharpness;
    private Spinner zoom;
    private Spinner exposure;
    private EditText targetYaw;
    private EditText targetPitch;
    private TextView status;
    private Button readPhoto;
    private Button applyPhoto;
    private Button readAngle;
    private Button setAngle;
    private Button angleTestStart;
    private Button angleTestStop;
    private TextView logText;
    private StringBuilder commandLog = new StringBuilder();
    private final Handler angleTestHandler = new Handler(Looper.getMainLooper());
    private boolean angleTestRunning;
    private float[] angleTestTargets;
    private int angleTestTargetIndex;
    private float testStartYaw;
    private float testStartPitch;
    private static final long ANGLE_TEST_SETTLE_MS = 1800L;
    private static final double ANGLE_TEST_MAX_READBACK_ERROR_DEG = 2.0;

    private boolean hasPhotoReadback;
    private Integer photoHdrSwitch;
    private boolean hasAngleReadback;
    private float lastYaw;
    private float lastPitch;
    private int lastGrf;

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(PanoLunaApp.get(base.getApplicationContext()).wrapLanguage(base));
    }

    @Override
    protected void onCreate(Bundle stateBundle) {
        app = PanoLunaApp.get(getApplicationContext());
        app.applyTheme(this);
        super.onCreate(stateBundle);
        setContentView(R.layout.activity_camera_options);

        format = bindSpinner(R.id.camera_lab_format, R.array.camera_lab_format_values);
        whiteBalance = bindSpinner(R.id.camera_lab_wb, R.array.camera_lab_wb_values);
        color = bindSpinner(R.id.camera_lab_color, R.array.camera_lab_color_values);
        sharpness = bindSpinner(R.id.camera_lab_sharpness, R.array.camera_lab_sharpness_values);
        zoom = bindSpinner(R.id.camera_lab_zoom, R.array.camera_lab_zoom_values);
        exposure = bindSpinner(R.id.camera_lab_ev, R.array.camera_lab_ev_values);
        targetYaw = findViewById(R.id.camera_lab_yaw);
        targetPitch = findViewById(R.id.camera_lab_pitch);
        status = findViewById(R.id.camera_lab_status);
        readPhoto = findViewById(R.id.camera_lab_read);
        applyPhoto = findViewById(R.id.camera_lab_apply);
        readAngle = findViewById(R.id.camera_lab_read_angle);
        setAngle = findViewById(R.id.camera_lab_set_angle);
        angleTestStart = findViewById(R.id.camera_lab_angle_test_start);
        angleTestStop = findViewById(R.id.camera_lab_angle_test_stop);
        logText = findViewById(R.id.camera_lab_log_text);

        angleTestStart.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { confirmAndStartAngleTest(); }
        });
        angleTestStop.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                stopAngleTest(getString(R.string.camera_lab_angle_test_interrupted));
            }
        });
        findViewById(R.id.camera_lab_log_copy).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { copyLog(); }
        });
        findViewById(R.id.camera_lab_log_clear).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) {
                if (angleTestRunning) return;
                commandLog.setLength(0);
                logText.setText("");
            }
        });

        readPhoto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { readPhotoSettings(); }
        });
        applyPhoto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { applyPhotoSettings(); }
        });
        readAngle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { readGimbalAngle(); }
        });
        setAngle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { confirmAndSetAngle(); }
        });
    }

    private Spinner bindSpinner(int id, int arrayId) {
        Spinner spinner = findViewById(id);
        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(this,
                arrayId, android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        return spinner;
    }

    private boolean canSend() {
        if (!app.isCameraConnected()) {
            showStatus(getString(R.string.camera_lab_not_connected));
            return false;
        }
        if (app.shooter().isBusy()) {
            showStatus(getString(R.string.camera_lab_busy));
            return false;
        }
        return true;
    }

    private void readPhotoSettings() {
        if (!canSend()) return;
        readPhoto.setEnabled(false);
        applyPhoto.setEnabled(false);
        showStatus(getString(R.string.camera_lab_reading));
        app.camera().fetchPhotographyOptions(PHOTO_FUNCTION_MODE, PHOTO_READ_TYPES,
                new CameraClient.Callback<byte[]>() {
                    @Override public void onResult(byte[] payload) {
                        readPhoto.setEnabled(true);
                        applyPhoto.setEnabled(true);
                        applyReadback(payload);
                    }
                    @Override public void onError(String message) {
                        readPhoto.setEnabled(true);
                        applyPhoto.setEnabled(true);
                        showStatus(getString(R.string.camera_lab_error, message));
                    }
                });
    }

    private void applyReadback(byte[] payload) {
        Proto.Reader reader = new Proto.Reader(payload);
        Integer photoSize = reader.intOrNull(40);
        Integer aspect = reader.intOrNull(30);
        photoHdrSwitch = reader.intOrNull(63);
        Integer wb = reader.intOrNull(39);
        Integer colorMode = reader.intOrNull(35);
        Integer sharpValue = reader.intOrNull(6);
        Double zoomValue = reader.doubleOrNull(53);
        Proto.Field evField = reader.find(7);
        Integer evTenths = evField != null && evField.isVarint() ? evField.asSInt() : null;

        boolean any = photoSize != null || aspect != null || wb != null || colorMode != null
                || sharpValue != null || zoomValue != null || evTenths != null;
        // Не разрешаем массовую запись, пока камера не вернула хотя бы ключевой код размера фото:
        // это защищает от применения экранных значений к неверно выбранному банку режима.
        hasPhotoReadback = photoSize != null;
        if (photoSize != null) setFormatSelection(photoSize, aspect);
        selectByValue(whiteBalance, wb, new int[]{0, 2500, 3200, 4000, 5600, 6500, 8000, 10000});
        selectByValue(color, colorMode, new int[]{1, 2, 5});
        selectByValue(sharpness, sharpValue, new int[]{0, 1, 2});
        if (zoomValue != null) {
            selectByValue(zoom, nearestZoom(zoomValue), new int[]{1, 2, 3, 6, 15});
        }
        selectByValue(exposure, evTenths, new int[]{-20, -10, -7, -3, 0, 3, 7, 10, 20});

        StringBuilder line = new StringBuilder("GET_PHOTOGRAPHY_OPTIONS · ");
        append(line, "photoResolution", photoSize);
        append(line, "photoSize", aspect);
        append(line, "HDR status (preserved)", photoHdrSwitch);
        append(line, "WB K", wb);
        append(line, "color", colorMode);
        append(line, "sharpness", sharpValue);
        append(line, "zoom", zoomValue);
        append(line, "EV×0.1", evTenths);
        if (!any) line.append("ответ без известных значений; проверьте текущий режим Фото и лог");
        showStatus(line.toString());
    }

    private static int nearestZoom(double value) {
        int[] values = {1, 2, 3, 6, 15};
        int best = values[0];
        for (int candidate : values) {
            if (Math.abs(candidate - value) < Math.abs(best - value)) best = candidate;
        }
        return best;
    }

    private void setFormatSelection(int resolution, Integer aspect) {
        int selection = -1;
        if (resolution == 34 && aspect != null && aspect == 4) selection = 0;
        else if (resolution == 29) selection = 1;
        else if (resolution == 30 && aspect != null && aspect == 1) selection = 2;
        else if (resolution == 54 && aspect != null && aspect == 2) selection = 3;
        else if (resolution == 33) selection = 4;
        if (selection >= 0) format.setSelection(selection, false);
    }

    private void selectByValue(Spinner spinner, Integer value, int[] choices) {
        if (value == null) return;
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) { spinner.setSelection(i, false); return; }
        }
    }

    private void selectByValue(Spinner spinner, int value, int[] choices) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) { spinner.setSelection(i, false); return; }
        }
    }

    private void applyPhotoSettings() {
        if (!canSend()) return;
        if (!hasPhotoReadback) {
            showStatus("Сначала прочитайте действующие параметры; затем можно применять значения.");
            return;
        }
        final List<PhotoWrite> writes = buildWrites();
        if (writes.isEmpty()) {
            showStatus("Нет параметров для записи");
            return;
        }
        readPhoto.setEnabled(false);
        applyPhoto.setEnabled(false);
        showStatus(getString(R.string.camera_lab_applying));
        applyNext(writes, 0);
    }

    private List<PhotoWrite> buildWrites() {
        List<PhotoWrite> writes = new ArrayList<PhotoWrite>();
        int f = format.getSelectedItemPosition();
        int[] size = {34, 29, 30, 54, 33};
        int[] aspect = {4, -1, 1, 2, -1};
        Proto.Writer formatValues = new Proto.Writer();
        formatValues.int32(40, size[f]);
        int[] formatTypes;
        if (aspect[f] >= 0) formatValues.int32(30, aspect[f]);
        if (photoHdrSwitch != null) formatValues.int32(63, photoHdrSwitch);
        if (aspect[f] >= 0 && photoHdrSwitch != null) formatTypes = new int[]{40, 63, 30};
        else if (aspect[f] >= 0) formatTypes = new int[]{40, 30};
        else if (photoHdrSwitch != null) formatTypes = new int[]{40, 63};
        else formatTypes = new int[]{40};
        writes.add(new PhotoWrite("photo format", formatTypes, formatValues.toByteArray()));

        int[] wbValues = {0, 2500, 3200, 4000, 5600, 6500, 8000, 10000};
        writes.add(intWrite("white balance", 39, wbValues[whiteBalance.getSelectedItemPosition()]));
        int[] colorValues = {1, 2, 5};
        writes.add(intWrite("color mode", 35, colorValues[color.getSelectedItemPosition()]));
        writes.add(intWrite("sharpness", 6, sharpness.getSelectedItemPosition()));
        int[] zoomValues = {1, 2, 3, 6, 15};
        Proto.Writer zoomValue = new Proto.Writer();
        zoomValue.double64(53, zoomValues[zoom.getSelectedItemPosition()]);
        writes.add(new PhotoWrite("zoom", new int[]{53}, zoomValue.toByteArray()));
        int[] evValues = {-20, -10, -7, -3, 0, 3, 7, 10, 20};
        Proto.Writer evValue = new Proto.Writer();
        evValue.sint32(7, evValues[exposure.getSelectedItemPosition()]);
        writes.add(new PhotoWrite("exposure compensation", new int[]{7}, evValue.toByteArray()));
        return writes;
    }

    private static PhotoWrite intWrite(String name, int type, int value) {
        Proto.Writer writer = new Proto.Writer();
        writer.int32(type, value);
        return new PhotoWrite(name, new int[]{type}, writer.toByteArray());
    }

    private void applyNext(final List<PhotoWrite> writes, final int index) {
        if (index >= writes.size()) {
            showStatus(getString(R.string.camera_lab_done)
                    + " (баланс белого может применяться несколько секунд)");
            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                @Override public void run() { readPhotoSettings(); }
            }, 4000L);
            return;
        }
        final PhotoWrite write = writes.get(index);
        app.camera().setPhotographyOptions(PHOTO_FUNCTION_MODE, write.types, write.values,
                new CameraClient.Callback<Boolean>() {
                    @Override public void onResult(Boolean accepted) {
                        if (accepted == null || !accepted) {
                            readPhoto.setEnabled(true);
                            applyPhoto.setEnabled(true);
                            showStatus("Камера не подтвердила запись: " + write.name
                                    + ". Остальные параметры не отправлялись.");
                            return;
                        }
                        showStatus("Команда принята: " + write.name + " (проверяю ответом GET)");
                        long settleMs = "white balance".equals(write.name) ? 4000L
                                : ("color mode".equals(write.name) ? 1500L : 0L);
                        if (settleMs == 0L) {
                            applyNext(writes, index + 1);
                        } else {
                            new android.os.Handler(getMainLooper()).postDelayed(new Runnable() {
                                @Override public void run() { applyNext(writes, index + 1); }
                            }, settleMs);
                        }
                    }
                    @Override public void onError(String message) {
                        readPhoto.setEnabled(true);
                        applyPhoto.setEnabled(true);
                        showStatus(getString(R.string.camera_lab_error, write.name + ": " + message));
                    }
                });
    }

    private void readGimbalAngle() {
        if (!canSend()) return;
        readAngle.setEnabled(false);
        showStatus("GET_ANGLE: read-only запрос");
        app.camera().fetchGimbalAngle(new CameraClient.Callback<CameraClient.GimbalAngle>() {
            @Override public void onResult(CameraClient.GimbalAngle angle) {
                readAngle.setEnabled(true);
                if (angle.yaw == null || angle.pitch == null) {
                    hasAngleReadback = false;
                    showStatus("GET_ANGLE ответ неполный: " + angle.rawHex);
                    return;
                }
                lastYaw = angle.yaw;
                lastPitch = angle.pitch;
                lastGrf = angle.grf == null ? -1 : angle.grf;
                hasAngleReadback = angle.responseCode == ProtoCodes.RESPONSE_OK;
                targetYaw.setText(String.format(Locale.US, "%.2f", lastYaw));
                targetPitch.setText(String.format(Locale.US, "%.2f", lastPitch));
                showStatus(String.format(Locale.US,
                        "GET_ANGLE cmd=%d grf=%s yaw=%.2f° pitch=%.2f° roll=%s · %s",
                        angle.responseCode, String.valueOf(angle.grf), angle.yaw, angle.pitch,
                        String.valueOf(angle.roll), angle.rawHex));
            }
            @Override public void onError(String message) {
                readAngle.setEnabled(true);
                hasAngleReadback = false;
                showStatus(getString(R.string.camera_lab_error, message));
            }
        });
    }

    private void confirmAndSetAngle() {
        if (!canSend()) return;
        if (!hasAngleReadback || lastGrf != 0) {
            showStatus("Сначала получите спокойное измерение GET_ANGLE с grf=0");
            return;
        }
        final float yaw;
        final float pitch;
        try {
            yaw = parseAngle(targetYaw.getText().toString());
            pitch = parseAngle(targetPitch.getText().toString());
        } catch (NumberFormatException e) {
            showStatus("Укажите числовые yaw и pitch");
            return;
        }
        if (!AngleTestPlan.isInRange(yaw, pitch)) {
            showStatus("Угол вне безопасного диапазона: yaw −180…+180° (без зоны hard-stop), pitch −57…+90°");
            return;
        }
        float dyaw = yaw - lastYaw;
        float dpitch = pitch - lastPitch;
        float distance = (float) Math.sqrt(dyaw * dyaw + dpitch * dpitch);
        if (distance < 0.05f || distance > MAX_ANGLE_TEST_STEP_DEG) {
            showStatus("SET_ANGLE разрешён только для ненулевого шага до 5° от последнего GET_ANGLE");
            return;
        }
        final float deltaYaw = dyaw;
        final float deltaPitch = dpitch;
        new AlertDialog.Builder(this)
                .setTitle(R.string.camera_lab_gimbal_title)
                .setMessage(getString(R.string.camera_lab_confirm_angle,
                        yaw, pitch, deltaYaw, deltaPitch))
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.camera_lab_send_angle,
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) {
                                sendAngle(yaw, pitch);
                            }
                        })
                .show();
    }

    private void sendAngle(float yaw, float pitch) {
        if (!canSend()) return;
        setAngle.setEnabled(false);
        showStatus("SET_ANGLE отправлен вручную. Дождитесь остановки и отдельно нажмите GET_ANGLE.");
        app.camera().setGimbalAngle(0f, pitch, yaw,
                new CameraClient.Callback<CameraClient.GimbalAngle>() {
                    @Override public void onResult(CameraClient.GimbalAngle angle) {
                        setAngle.setEnabled(true);
                        showStatus(getString(R.string.camera_lab_angle_result,
                                angle.responseCode, String.valueOf(angle.grf),
                                formatFloat(angle.yaw), formatFloat(angle.pitch)));
                    }
                    @Override public void onError(String message) {
                        setAngle.setEnabled(true);
                        showStatus(getString(R.string.camera_lab_error, message));
                    }
                });
    }

    private void confirmAndStartAngleTest() {
        if (!canSend()) return;
        new AlertDialog.Builder(this)
                .setTitle(R.string.camera_lab_gimbal_title)
                .setMessage(R.string.camera_lab_angle_test_confirm)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(R.string.camera_lab_angle_test_start,
                        new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface dialog, int which) {
                                startAngleTest();
                            }
                        })
                .show();
    }

    private void startAngleTest() {
        if (!canSend() || angleTestRunning) return;
        angleTestRunning = true;
        setTestControlsEnabled(false);
        angleTestStart.setEnabled(false);
        angleTestStop.setEnabled(true);
        appendLog("TEST START", "yaw/pitch ±5°, protocol-survey limits FW 1.1.15 (not maker spec), "
                + "FW 1.2.7 may differ; return to baseline; no panorama mode");
        showStatus("Автотест: получаем исходный GET_ANGLE…");
        app.camera().fetchGimbalAngle(new CameraClient.Callback<CameraClient.GimbalAngle>() {
            @Override public void onResult(CameraClient.GimbalAngle angle) {
                logAngle("GET_ANGLE baseline", angle, "baseline");
                if (!validTestReadback(angle)) {
                    stopAngleTest("нет полного безопасного исходного GET_ANGLE с grf=0");
                    return;
                }
                testStartYaw = angle.yaw;
                testStartPitch = angle.pitch;
                lastYaw = angle.yaw;
                lastPitch = angle.pitch;
                lastGrf = angle.grf;
                try {
                    angleTestTargets = AngleTestPlan.targets(testStartYaw, testStartPitch);
                } catch (IllegalArgumentException edge) {
                    stopAngleTest("исходная поза слишком близка к документированной границе; движение отменено");
                    return;
                }
                angleTestTargetIndex = 0;
                sendNextTestTarget();
            }
            @Override public void onError(String message) {
                appendLog("GET_ANGLE baseline", "ERROR=" + message);
                stopAngleTest("исходный GET_ANGLE завершился ошибкой: " + message);
            }
        });
    }

    private boolean withinDocumentedSafeRange(float yaw, float pitch) {
        return AngleTestPlan.isInRange(yaw, pitch);
    }

    private boolean validTestReadback(CameraClient.GimbalAngle angle) {
        return angle != null && angle.responseCode == ProtoCodes.RESPONSE_OK
                && angle.grf != null && angle.grf == 0
                && angle.yaw != null && angle.pitch != null;
    }

    private void sendNextTestTarget() {
        if (!angleTestRunning) return;
        if (angleTestTargetIndex >= angleTestTargets.length) {
            double baselineError = Math.hypot(lastYaw - testStartYaw, lastPitch - testStartPitch);
            String result = baselineError <= ANGLE_TEST_MAX_READBACK_ERROR_DEG ? "PASS" : "FAIL";
            appendLog("FINAL BASELINE", String.format(Locale.US,
                    "startYaw=%.2f startPitch=%.2f finalYaw=%.2f finalPitch=%.2f "
                            + "error=%.2f° result=%s threshold=%.2f°",
                    testStartYaw, testStartPitch, lastYaw, lastPitch, baselineError,
                    result, ANGLE_TEST_MAX_READBACK_ERROR_DEG));
            stopAngleTest(result + ": " + (baselineError <= ANGLE_TEST_MAX_READBACK_ERROR_DEG
                    ? "исходная поза восстановлена в пределах допуска"
                    : "исходная поза не восстановлена; дальнейшие команды отменены"));
            return;
        }
        final float plannedYaw = angleTestTargets[angleTestTargetIndex];
        final float plannedPitch = angleTestTargets[angleTestTargetIndex + 1];
        final float yaw;
        final float pitch;
        try {
            float[] bounded = AngleTestPlan.boundedTarget(lastYaw, lastPitch,
                    plannedYaw, plannedPitch);
            yaw = bounded[0];
            pitch = bounded[1];
        } catch (IllegalArgumentException unsafe) {
            stopAngleTest("цель вне консервативного безопасного диапазона — отменено");
            return;
        }
        appendLog("SET_ANGLE target", String.format(Locale.US,
                "yaw=%s pitch=%s roll=0.00 plannedYaw=%s plannedPitch=%s",
                fmt(yaw), fmt(pitch), fmt(plannedYaw), fmt(plannedPitch)));
        showStatus(String.format(Locale.US, "Автотест: SET_ANGLE yaw %s°, pitch %s°",
                fmt(yaw), fmt(pitch)));
        app.camera().setGimbalAngle(0f, pitch, yaw,
                new CameraClient.Callback<CameraClient.GimbalAngle>() {
                    @Override public void onResult(CameraClient.GimbalAngle angle) {
                        logAngle("SET_ANGLE response", angle, "ack/readback payload");
                        if (angle.responseCode != ProtoCodes.RESPONSE_OK) {
                            stopAngleTest("SET_ANGLE response code=" + angle.responseCode);
                            return;
                        }
                        angleTestHandler.postDelayed(new Runnable() {
                            @Override public void run() {
                                readTestTarget(yaw, pitch, plannedYaw, plannedPitch);
                            }
                        }, ANGLE_TEST_SETTLE_MS);
                    }
                    @Override public void onError(String message) {
                        appendLog("SET_ANGLE", "ERROR=" + message);
                        stopAngleTest("ошибка SET_ANGLE: " + message);
                    }
                });
    }

    private void readTestTarget(final float targetYaw, final float targetPitch,
                                final float plannedYaw, final float plannedPitch) {
        if (!angleTestRunning) return;
        showStatus("Автотест: GET_ANGLE readback…");
        app.camera().fetchGimbalAngle(new CameraClient.Callback<CameraClient.GimbalAngle>() {
            @Override public void onResult(CameraClient.GimbalAngle angle) {
                logAngle("GET_ANGLE readback", angle,
                        "commandYaw=" + fmt(targetYaw) + " commandPitch=" + fmt(targetPitch)
                                + " plannedYaw=" + fmt(plannedYaw)
                                + " plannedPitch=" + fmt(plannedPitch));
                if (!validTestReadback(angle)) {
                    stopAngleTest("GET_ANGLE readback неполный, ошибка или grf≠0");
                    return;
                }
                double commandError = Math.hypot(angle.yaw - targetYaw, angle.pitch - targetPitch);
                double plannedError = Math.hypot(angle.yaw - plannedYaw, angle.pitch - plannedPitch);
                boolean commandMatched = commandError <= ANGLE_TEST_MAX_READBACK_ERROR_DEG;
                boolean plannedReached = plannedError <= ANGLE_TEST_MAX_READBACK_ERROR_DEG;
                appendLog("VERIFY", String.format(Locale.US,
                        "commandError=%.2f° plannedError=%.2f° result=%s",
                        commandError, plannedError,
                        !commandMatched ? "MISMATCH" : plannedReached ? "PASS" : "INTERMEDIATE"));
                if (!commandMatched) {
                    stopAngleTest("readback не совпал с последней командой; дальнейшее движение отменено");
                    return;
                }
                lastYaw = angle.yaw;
                lastPitch = angle.pitch;
                lastGrf = angle.grf;
                if (plannedReached) {
                    angleTestTargetIndex += 2;
                    sendNextTestTarget();
                } else {
                    appendLog("STEP CONTINUE", "нужна ещё одна ограниченная команда к запрошенной цели");
                    sendNextTestTarget();
                }
            }
            @Override public void onError(String message) {
                appendLog("GET_ANGLE readback", "ERROR=" + message);
                stopAngleTest("ошибка/таймаут GET_ANGLE: " + message);
            }
        });
    }

    private void stopAngleTest(String reason) {
        if (!angleTestRunning) return;
        angleTestRunning = false;
        angleTestHandler.removeCallbacksAndMessages(null);
        setTestControlsEnabled(true);
        angleTestStart.setEnabled(true);
        angleTestStop.setEnabled(false);
        appendLog("TEST END", reason);
        showStatus(reason);
    }

    private void setTestControlsEnabled(boolean enabled) {
        readPhoto.setEnabled(enabled);
        applyPhoto.setEnabled(enabled);
        readAngle.setEnabled(enabled);
        setAngle.setEnabled(enabled);
    }

    private void logAngle(String label, CameraClient.GimbalAngle angle, String details) {
        if (angle == null) {
            appendLog(label, "null response; " + details);
            return;
        }
        appendLog(label, String.format(Locale.US,
                "grf=%s code=%d roll=%s pitch=%s yaw=%s details=%s raw=%s",
                String.valueOf(angle.grf), angle.responseCode, formatFloat(angle.roll),
                formatFloat(angle.pitch), formatFloat(angle.yaw), details,
                angle.rawHex == null ? "<unavailable>" : angle.rawHex));
    }

    private void appendLog(String label, String details) {
        String timestamp = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US) {{
            setTimeZone(TimeZone.getTimeZone("UTC"));
        }}.format(new Date());
        commandLog.append(timestamp).append(" | ").append(label).append(" | ")
                .append(details).append('\n');
        logText.setText(commandLog.toString());
        final android.widget.ScrollView scroll = findViewById(R.id.camera_lab_log_scroll);
        scroll.post(new Runnable() {
            @Override public void run() { scroll.fullScroll(View.FOCUS_DOWN); }
        });
    }

    private void copyLog() {
        if (commandLog.length() == 0) {
            Toast.makeText(this, R.string.camera_lab_log_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        ClipboardManager clipboard = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        clipboard.setPrimaryClip(ClipData.newPlainText("PanoLuna camera lab log", commandLog.toString()));
        Toast.makeText(this, R.string.camera_lab_log_copied, Toast.LENGTH_SHORT).show();
    }

    private static String fmt(float value) {
        return String.format(Locale.US, "%.2f", Math.abs(value) < 0.005f ? 0f : value);
    }

    @Override
    protected void onDestroy() {
        if (angleTestRunning) {
            stopAngleTest(getString(R.string.camera_lab_angle_test_interrupted));
        }
        angleTestHandler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private static float parseAngle(String value) {
        return Float.parseFloat(value.trim().replace(',', '.'));
    }

    private static String formatFloat(Float value) {
        if (value == null) return "--";
        return String.format(Locale.US, "%.2f", Math.abs(value) < 0.005f ? 0f : value);
    }

    private void showStatus(String message) {
        status.setText(message);
    }

    private static void append(StringBuilder out, String label, Object value) {
        if (value != null) out.append(label).append('=').append(value).append(" · ");
    }

    private static final class PhotoWrite {
        final String name;
        final int[] types;
        final byte[] values;
        PhotoWrite(String name, int[] types, byte[] values) {
            this.name = name;
            this.types = types;
            this.values = values;
        }
    }
}
