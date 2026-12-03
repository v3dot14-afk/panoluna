package com.panoluna.app.data;

import android.content.Context;
import android.content.SharedPreferences;

import com.panoluna.app.camera.PanoPlan;

/**
 * Настройки приложения в локальном {@link SharedPreferences}.
 *
 * Здесь хранятся адрес камеры, таймаут, безопасное распределение кадров панорамы, тема и язык.
 * Пароль Wi-Fi и настройки качества фотографий приложение не сохраняет. clearAll()
 * очищает только эти локальные предпочтения и не отправляет команд камере.
 */
public final class Settings {

    private static final String PREFS = "panoluna";

    private static final String KEY_HOST = "camera_host";
    private static final String KEY_PORT = "camera_port";
    private static final String KEY_KEEP_ALIVE = "keep_alive_seconds";
    private static final String KEY_TIMEOUT = "request_timeout_ms";

    private static final String KEY_INVERT_PAN = "invert_pan";
    private static final String KEY_INVERT_TILT = "invert_tilt";

    private static final String KEY_PANO_PAN_MIN = "pano_pan_min_deg";
    private static final String KEY_PANO_PAN_MAX = "pano_pan_max_deg";
    private static final String KEY_PANO_PITCH_ROW_1 = "pano_pitch_row_1_deg";
    private static final String KEY_PANO_PITCH_ROW_2 = "pano_pitch_row_2_deg";
    private static final String KEY_PANO_PITCH_ROW_3 = "pano_pitch_row_3_deg";
    private static final String KEY_PANO_PITCH_ROW_4 = "pano_pitch_row_4_deg";
    private static final String KEY_PANO_DELAY = "pano_shot_delay_ms";

    private static final String KEY_USE_MJPEG = "use_mjpeg_preview";

    private static final String KEY_THEME = "theme_mode";
    private static final String KEY_LANGUAGE = "language";

    /** Темы. */
    public static final int THEME_DARK = 0;
    public static final int THEME_LIGHT = 1;
    public static final int THEME_SYSTEM = 2;

    private final SharedPreferences prefs;

    public Settings(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public SharedPreferences raw() {
        return prefs;
    }

    // ---- Сеть ----

    public String getHost() {
        return prefs.getString(KEY_HOST, "192.168.42.1");
    }

    public void setHost(String value) {
        prefs.edit().putString(KEY_HOST, value == null ? "" : value.trim()).apply();
    }

    public int getPort() {
        return prefs.getInt(KEY_PORT, 6666);
    }

    public void setPort(int value) {
        prefs.edit().putInt(KEY_PORT, value).apply();
    }

    public int getKeepAliveSeconds() {
        return prefs.getInt(KEY_KEEP_ALIVE, 3);
    }

    public long getRequestTimeoutMs() {
        return prefs.getLong(KEY_TIMEOUT, 6000L);
    }

    public void setRequestTimeoutMs(long value) {
        prefs.edit().putLong(KEY_TIMEOUT, value).apply();
    }

    // ---- Инверсия для низкоуровневой команды MOVE; интерфейс панорамы MOVE не использует. ----

    public boolean isInvertPan() {
        return prefs.getBoolean(KEY_INVERT_PAN, false);
    }

    public boolean isInvertTilt() {
        return prefs.getBoolean(KEY_INVERT_TILT, false);
    }

    // ---- Распределение панорамных кадров ----

    public float getPanoPanMin() {
        return prefs.getFloat(KEY_PANO_PAN_MIN, PanoPlan.PAN_MIN_DEG);
    }

    public float getPanoPanMax() {
        return prefs.getFloat(KEY_PANO_PAN_MAX, PanoPlan.PAN_MAX_DEG);
    }

    /** Pitch четырёх рядов снизу вверх. Число кадров каждого ряда зафиксировано в плане. */
    public float[] getPanoRowPitches() {
        return new float[]{
                prefs.getFloat(KEY_PANO_PITCH_ROW_1, PanoPlan.PITCH_BOTTOM_ROW_DEG),
                prefs.getFloat(KEY_PANO_PITCH_ROW_2,
                        PanoPlan.PITCH_BOTTOM_ROW_DEG + PanoPlan.ROW_PITCH_STEP_DEG),
                prefs.getFloat(KEY_PANO_PITCH_ROW_3,
                        PanoPlan.PITCH_BOTTOM_ROW_DEG + 2f * PanoPlan.ROW_PITCH_STEP_DEG),
                prefs.getFloat(KEY_PANO_PITCH_ROW_4, PanoPlan.PITCH_TOP_ROW_DEG)
        };
    }

    /**
     * Сохраняет только безопасную редактируемую раскладку. Проверка выполняется и здесь,
     * и в фабрике PanoPlan, чтобы неверные значения не попали в SharedPreferences.
     */
    public void setPanoDistribution(float panMin, float panMax, float[] rowPitches) {
        if (!PanoPlan.isValidDistribution(panMin, panMax, rowPitches)) {
            throw new IllegalArgumentException("Pan/Pitch distribution outside manufacturer-safe limits");
        }
        prefs.edit()
                .putFloat(KEY_PANO_PAN_MIN, panMin)
                .putFloat(KEY_PANO_PAN_MAX, panMax)
                .putFloat(KEY_PANO_PITCH_ROW_1, rowPitches[0])
                .putFloat(KEY_PANO_PITCH_ROW_2, rowPitches[1])
                .putFloat(KEY_PANO_PITCH_ROW_3, rowPitches[2])
                .putFloat(KEY_PANO_PITCH_ROW_4, rowPitches[3])
                .apply();
    }

    /** Время после кадра, чтобы камера успела закончить запись файла перед следующим захватом. */
    public long getPanoShotDelayMs() {
        return prefs.getLong(KEY_PANO_DELAY, 8000L);
    }

    public void setPanoShotDelayMs(long value) {
        prefs.edit().putLong(KEY_PANO_DELAY, value).apply();
    }

    // ---- Anteprima ----

    public boolean useMjpegPreview() {
        return prefs.getBoolean(KEY_USE_MJPEG, true);
    }

    public void setUseMjpegPreview(boolean value) {
        prefs.edit().putBoolean(KEY_USE_MJPEG, value).apply();
    }

    // ---- Тема ----

    /** 0 = тёмная, 1 = светлая, 2 = как в системе. */
    public int themeMode() {
        return prefs.getInt(KEY_THEME, THEME_DARK);
    }

    /**
     * true, если сейчас должна быть тёмная тема.
     *
     * Для THEME_SYSTEM раньше безусловно возвращал true — «как в системе» фактически означало
     * «всегда тёмная». Теперь системный режим читается из ресурсов (values-night сам
     * подставляет нужный bool).
     */
    public boolean darkTheme() {
        return themeMode() == THEME_DARK;
    }

    /**
     * Язык интерфейса: 0 как в системе, 1 английский, 2 русский.
     *
     * Хранится отдельно от системной локали: приложение не меняет язык телефона,
     * а подставляет свой через LocaleList, поэтому остальные приложения остаются
     * на языке пользователя.
     */
    public static final int LANGUAGE_SYSTEM = 0;
    public static final int LANGUAGE_EN = 1;
    public static final int LANGUAGE_RU = 2;

    public int languageMode() {
        return prefs.getInt(KEY_LANGUAGE, LANGUAGE_SYSTEM);
    }

    public void setLanguageMode(int mode) {
        prefs.edit().putInt(KEY_LANGUAGE, mode).apply();
    }

    public void setThemeMode(int mode) {
        prefs.edit().putInt(KEY_THEME, mode).apply();
    }

    /** Cancella tutto: credenziaли Wi-Fi, настройки, работы. Используется из Настроек. */
    public void clearAll() {
        prefs.edit().clear().apply();
    }
}
