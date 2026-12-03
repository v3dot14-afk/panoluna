package com.panoluna.app.ui;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import com.panoluna.app.BuildConfig;
import com.panoluna.app.PanoLunaApp;
import com.panoluna.app.R;
import com.panoluna.app.camera.PanoPlan;
import com.panoluna.app.data.Settings;

/**
 * Настройки приложения: адрес камеры, безопасная раскладка панорамы и внешний вид.
 * Сетевая пара Wi-Fi больше не сохраняется: подключение к сети камеры делается вручную.
 */
public final class SettingsActivity extends Activity {

    /**
     * Язык интерфейса выбирается в настройках и подставляется здесь: строки
     * берутся из нужного values-* ещё до создания окна, и смена языка применяется
     * без перезапуска приложения.
     */
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(PanoLunaApp.get(base.getApplicationContext()).wrapLanguage(base));
    }

    private PanoLunaApp app;
    private EditText host;
    private EditText port;
    private EditText timeout;
    private EditText panoPanMin;
    private EditText panoPanMax;
    private EditText[] panoRowPitches;
    private TextView panoCoordinatePreview;
    private android.widget.Spinner themeSpinner;
    private android.widget.Spinner languageSpinner;

    /** Была ли тёмная тема применена: нужно для автоматического режима. */
    private boolean appliedDark;
    private boolean clearingData;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        app = PanoLunaApp.get(getApplicationContext());
        app.applyTheme(this);
        super.onCreate(savedInstanceState);
        appliedDark = app.isDarkNow(this);
        setContentView(R.layout.activity_settings);

        host = findViewById(R.id.set_host);
        port = findViewById(R.id.set_port);
        timeout = findViewById(R.id.set_timeout);
        panoPanMin = findViewById(R.id.set_pano_pan_min);
        panoPanMax = findViewById(R.id.set_pano_pan_max);
        panoRowPitches = new EditText[]{
                findViewById(R.id.set_pano_pitch_row_1),
                findViewById(R.id.set_pano_pitch_row_2),
                findViewById(R.id.set_pano_pitch_row_3),
                findViewById(R.id.set_pano_pitch_row_4)
        };
        panoCoordinatePreview = findViewById(R.id.set_pano_coordinate_preview);
        themeSpinner = findViewById(R.id.set_theme_mode);
        languageSpinner = findViewById(R.id.set_language);

        host.setText(app.settings().getHost());
        port.setText(String.valueOf(app.settings().getPort()));
        timeout.setText(String.valueOf(app.settings().getRequestTimeoutMs()));
        panoPanMin.setText(formatAngle(app.settings().getPanoPanMin()));
        panoPanMax.setText(formatAngle(app.settings().getPanoPanMax()));
        float[] savedPitches = app.settings().getPanoRowPitches();
        for (int i = 0; i < panoRowPitches.length; i++) {
            panoRowPitches[i].setText(formatAngle(savedPitches[i]));
        }
        android.text.TextWatcher coordinateWatcher = new android.text.TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(android.text.Editable editable) {
                updatePanoCoordinatePreview();
            }
        };
        panoPanMin.addTextChangedListener(coordinateWatcher);
        panoPanMax.addTextChangedListener(coordinateWatcher);
        for (EditText pitchField : panoRowPitches) {
            pitchField.addTextChangedListener(coordinateWatcher);
        }
        updatePanoCoordinatePreview();

        // Спиннер темы: порядок ровно как в strings/settings_theme_options:
        // 0 тёмная, 1 светлая, 2 как в системе. Значения Settings.THEME_* совпадают.
        android.widget.ArrayAdapter<CharSequence> themeAdapter =
                android.widget.ArrayAdapter.createFromResource(this,
                        R.array.settings_theme_options,
                        android.R.layout.simple_spinner_item);
        themeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        themeSpinner.setAdapter(themeAdapter);
        themeSpinner.setSelection(app.settings().themeMode(), false);
        // Спиннер языка: 0 как в системе, 1 English, 2 Русский — порядок как в
        // settings_language_options и как в Settings.LANGUAGE_*.
        android.widget.ArrayAdapter<CharSequence> langAdapter =
                android.widget.ArrayAdapter.createFromResource(this,
                        R.array.settings_language_options,
                        android.R.layout.simple_spinner_item);
        langAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        languageSpinner.setAdapter(langAdapter);
        languageSpinner.setSelection(app.settings().languageMode(), false);
        languageSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view,
                                       int position, long id) {
                if (position == app.settings().languageMode()) {
                    return;
                }
                app.settings().setLanguageMode(position);
                // Пересоздаём окно: строки читаются в attachBaseContext, и без
                // пересоздания они остались бы от прежней локали.
                recreate();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

        themeSpinner.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(android.widget.AdapterView<?> parent, android.view.View view,
                                       int position, long id) {
                if (position == app.settings().themeMode()) {
                    return;
                }
                app.settings().setThemeMode(position);
                // Пересоздание обязательно: цвета берутся из темы в attachBaseContext
                // и в onCreate, уже созданное окно их не перечитает.
                recreate();
            }

            @Override
            public void onNothingSelected(android.widget.AdapterView<?> parent) {
            }
        });

        Button photoOptions = findViewById(R.id.set_camera_photo_options);
        photoOptions.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                startActivity(new android.content.Intent(SettingsActivity.this,
                        CameraOptionsActivity.class));
            }
        });

        Button savePano = findViewById(R.id.set_pano_save);
        savePano.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                if (savePanoDistribution(true)) {
                    android.widget.Toast.makeText(SettingsActivity.this,
                            R.string.settings_plan_saved, android.widget.Toast.LENGTH_SHORT).show();
                }
            }
        });

        Button clear = findViewById(R.id.set_clear);
        clear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                new android.app.AlertDialog.Builder(SettingsActivity.this)
                        .setTitle(R.string.settings_clear)
                        .setNegativeButton(android.R.string.cancel, null)
                        .setPositiveButton(android.R.string.ok,
                                new android.content.DialogInterface.OnClickListener() {
                                    @Override
                                    public void onClick(android.content.DialogInterface dialog,
                                                        int which) {
                                        clearingData = true;
                                        app.settings().clearAll();
                                        finish();
                                    }
                                })
                        .show();
            }
        });

        TextView version = findViewById(R.id.set_version);
        version.setText(getString(R.string.settings_version) + " "
                + BuildConfig.VERSION_NAME + "  ·  " + app.settings().getHost());
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!clearingData) save();
    }

    private void save() {
        app.settings().setHost(host.getText().toString());
        app.settings().setPort(parseInt(port.getText().toString(), 6666));
        app.settings().setRequestTimeoutMs(parseLong(timeout.getText().toString(), 6000L));
        // Сохраняем раскладку и при уходе со страницы, но только если все поля допустимы.
        // При ошибке остаётся последняя корректная конфигурация, а не частичный набор углов.
        savePanoDistribution(false);
    }

    private boolean savePanoDistribution(boolean showError) {
        float panMinValue = parseAngle(panoPanMin.getText().toString());
        float panMaxValue = parseAngle(panoPanMax.getText().toString());
        float[] pitches = new float[panoRowPitches.length];
        for (int i = 0; i < panoRowPitches.length; i++) {
            pitches[i] = parseAngle(panoRowPitches[i].getText().toString());
        }

        boolean panMinValid = isFinite(panMinValue)
                && panMinValue >= PanoPlan.MIN_EDITABLE_PAN_DEG
                && panMinValue <= PanoPlan.MAX_EDITABLE_PAN_DEG
                && panMinValue < panMaxValue;
        boolean panMaxValid = isFinite(panMaxValue)
                && panMaxValue >= PanoPlan.MIN_EDITABLE_PAN_DEG
                && panMaxValue <= PanoPlan.MAX_EDITABLE_PAN_DEG
                && panMinValue < panMaxValue;
        panoPanMin.setError(panMinValid ? null : getString(R.string.settings_plan_invalid_value));
        panoPanMax.setError(panMaxValid ? null : getString(R.string.settings_plan_invalid_value));

        float previous = Float.NEGATIVE_INFINITY;
        boolean pitchFieldsValid = true;
        for (int i = 0; i < pitches.length; i++) {
            float pitch = pitches[i];
            boolean valid = isFinite(pitch)
                    && pitch >= PanoPlan.MIN_EDITABLE_PITCH_DEG
                    && pitch <= PanoPlan.MAX_EDITABLE_PITCH_DEG
                    && pitch > previous;
            panoRowPitches[i].setError(valid ? null :
                    getString(R.string.settings_plan_invalid_value));
            pitchFieldsValid &= valid;
            previous = pitch;
        }

        if (!panMinValid || !panMaxValid || !pitchFieldsValid
                || !PanoPlan.isValidDistribution(panMinValue, panMaxValue, pitches)) {
            if (showError) {
                android.widget.Toast.makeText(this, R.string.settings_plan_invalid,
                        android.widget.Toast.LENGTH_LONG).show();
            }
            return false;
        }
        app.settings().setPanoDistribution(panMinValue, panMaxValue, pitches);
        return true;
    }

    /** Обновляет список координат по текущим значениям полей, строго в порядке съёмки. */
    private void updatePanoCoordinatePreview() {
        if (panoCoordinatePreview == null) return;

        float panMinValue = parseAngle(panoPanMin.getText().toString());
        float panMaxValue = parseAngle(panoPanMax.getText().toString());
        float[] pitches = new float[panoRowPitches.length];
        for (int i = 0; i < panoRowPitches.length; i++) {
            pitches[i] = parseAngle(panoRowPitches[i].getText().toString());
        }
        if (!PanoPlan.isValidDistribution(panMinValue, panMaxValue, pitches)) {
            panoCoordinatePreview.setText(R.string.settings_plan_coordinates_invalid);
            return;
        }

        PanoPlan plan = PanoPlan.shot27(panMinValue, panMaxValue, pitches);
        StringBuilder preview = new StringBuilder();
        int currentRow = -1;
        for (PanoPlan.Shot shot : plan.shots()) {
            if (shot.zenith) {
                if (preview.length() > 0) preview.append('\n');
                preview.append(getString(R.string.settings_plan_coordinate_zenith,
                        shot.index + 1)).append('\n');
            } else if (shot.row != currentRow) {
                if (preview.length() > 0) preview.append('\n');
                int firstFrame = shot.index + 1;
                int lastFrame = firstFrame + plan.getRowShotCount(shot.row) - 1;
                preview.append(getString(R.string.settings_plan_coordinate_row,
                        shot.row + 1, firstFrame, lastFrame)).append('\n');
                currentRow = shot.row;
            }
            preview.append(getString(R.string.settings_plan_coordinate_frame,
                    shot.index + 1, formatCoordinate(shot.pan), formatCoordinate(shot.tilt)))
                    .append('\n');
        }
        if (preview.length() > 0) preview.setLength(preview.length() - 1);
        panoCoordinatePreview.setText(preview.toString());
    }

    private String formatCoordinate(float value) {
        if (Math.abs(value) < 0.005f) value = 0f;
        android.os.LocaleList locales = getResources().getConfiguration().getLocales();
        java.util.Locale locale = locales.isEmpty() ? java.util.Locale.getDefault() : locales.get(0);
        return String.format(locale, "%+.2f", value).replace('-', '\u2212');
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return Long.parseLong(value.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static float parseAngle(String value) {
        try {
            return Float.parseFloat(value.trim().replace(',', '.'));
        } catch (Exception e) {
            return Float.NaN;
        }
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    private static String formatAngle(float value) {
        return String.format(java.util.Locale.US, "%.2f", value);
    }

    /**
     * Система сменила день/ночь при открытых настройках: в автоматическом режиме
     * перекрашиваемся сразу, не дожидаясь перезапуска.
     */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (app != null && app.isDarkNow(this) != appliedDark) {
            recreate();
        }
    }
}
