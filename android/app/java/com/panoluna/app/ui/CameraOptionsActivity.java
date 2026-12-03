package com.panoluna.app.ui;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.Spinner;
import android.widget.TextView;

import com.panoluna.app.PanoLunaApp;
import com.panoluna.app.R;
import com.panoluna.app.camera.CameraClient;
import com.panoluna.app.proto.Proto;
import com.panoluna.app.proto.ProtoCodes;

import java.util.ArrayList;
import java.util.List;

/** Фото-параметры: опрос, выбор и запись с последующим readback. Угловых тестов здесь нет. */
public final class CameraOptionsActivity extends Activity {
    private static final int PHOTO_FUNCTION_MODE = 6;
    private static final int[] PHOTO_READ_TYPES = {30, 6, 7, 35, 39, 40, 53, 63};

    private PanoLunaApp app;
    private Spinner format;
    private Spinner whiteBalance;
    private Spinner color;
    private Spinner sharpness;
    private Spinner zoom;
    private Spinner exposure;
    private TextView status;
    private Button readPhoto;
    private Button applyPhoto;
    private Integer photoHdrSwitch;
    private boolean hasPhotoReadback;
    private boolean applying;
    private final Handler handler = new Handler(Looper.getMainLooper());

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
        status = findViewById(R.id.camera_lab_status);
        readPhoto = findViewById(R.id.camera_lab_read);
        applyPhoto = findViewById(R.id.camera_lab_apply);

        readPhoto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { readPhotoSettings(); }
        });
        applyPhoto.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View view) { applyPhotoSettings(); }
        });

        if (app.isCameraConnected()) {
            readPhotoSettings();
        } else {
            showStatus(getString(R.string.camera_lab_not_connected));
        }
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
        if (!canSend() || applying) return;
        setControlsEnabled(false);
        showStatus(getString(R.string.camera_lab_reading));
        app.camera().fetchPhotographyOptions(PHOTO_FUNCTION_MODE, PHOTO_READ_TYPES,
                new CameraClient.Callback<byte[]>() {
                    @Override public void onResult(byte[] payload) {
                        setControlsEnabled(true);
                        applyReadback(payload);
                    }

                    @Override public void onError(String message) {
                        setControlsEnabled(true);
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

        hasPhotoReadback = photoSize != null;
        if (photoSize != null) setFormatSelection(photoSize, aspect);
        selectByValue(whiteBalance, wb, new int[]{0, 2500, 3200, 4000, 5600, 6500, 8000, 10000});
        selectByValue(color, colorMode, new int[]{1, 2, 5});
        selectByValue(sharpness, sharpValue, new int[]{0, 1, 2});
        if (zoomValue != null) selectByValue(zoom, nearestZoom(zoomValue), new int[]{1, 2, 3, 6, 15});
        selectByValue(exposure, evTenths, new int[]{-20, -10, -7, -3, 0, 3, 7, 10, 20});

        StringBuilder line = new StringBuilder("GET_PHOTOGRAPHY_OPTIONS · ");
        append(line, "photoResolution", photoSize);
        append(line, "photoSize", aspect);
        append(line, "HDR (preserved)", photoHdrSwitch);
        append(line, "WB K", wb);
        append(line, "color", colorMode);
        append(line, "sharpness", sharpValue);
        append(line, "zoom", zoomValue);
        append(line, "EV×0.1", evTenths);
        if (line.toString().endsWith("· ")) {
            line.append("ответ не содержит известных значений");
        }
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
            if (choices[i] == value) {
                spinner.setSelection(i, false);
                return;
            }
        }
    }

    private void selectByValue(Spinner spinner, int value, int[] choices) {
        for (int i = 0; i < choices.length; i++) {
            if (choices[i] == value) {
                spinner.setSelection(i, false);
                return;
            }
        }
    }

    private void applyPhotoSettings() {
        if (!canSend() || applying) return;
        if (!hasPhotoReadback) {
            showStatus(getString(R.string.camera_lab_reading));
            return;
        }
        final List<PhotoWrite> writes = buildWrites();
        applying = true;
        setControlsEnabled(false);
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
            applying = false;
            setControlsEnabled(true);
            showStatus(getString(R.string.camera_lab_done));
            handler.postDelayed(new Runnable() {
                @Override public void run() { readPhotoSettings(); }
            }, 4000L);
            return;
        }

        final PhotoWrite write = writes.get(index);
        app.camera().setPhotographyOptions(PHOTO_FUNCTION_MODE, write.types, write.values,
                new CameraClient.Callback<Boolean>() {
                    @Override public void onResult(Boolean accepted) {
                        if (accepted == null || !accepted) {
                            finishApply("Камера не подтвердила запись: " + write.name);
                            return;
                        }
                        long settleMs = "white balance".equals(write.name) ? 4000L
                                : ("color mode".equals(write.name) ? 1500L : 0L);
                        if (settleMs == 0L) {
                            applyNext(writes, index + 1);
                        } else {
                            handler.postDelayed(new Runnable() {
                                @Override public void run() { applyNext(writes, index + 1); }
                            }, settleMs);
                        }
                    }

                    @Override public void onError(String message) {
                        finishApply(getString(R.string.camera_lab_error,
                                write.name + ": " + message));
                    }
                });
    }

    private void finishApply(String message) {
        applying = false;
        setControlsEnabled(true);
        showStatus(message);
    }

    private void setControlsEnabled(boolean enabled) {
        readPhoto.setEnabled(enabled);
        applyPhoto.setEnabled(enabled);
    }

    private void showStatus(String message) {
        status.setText(message == null ? "" : message);
    }

    private static void append(StringBuilder out, String label, Object value) {
        if (value != null) out.append(label).append('=').append(value).append(" · ");
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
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
