package com.panoluna.app.camera;

import java.util.ArrayList;
import java.util.List;

/**
 * План сферической панорамы из 27 кадров: 6 + 7 + 7 + 6 горизонтальных точек и зенит.
 *
 * Каждая цель — абсолютный угол. Pan хранится в непрерывной координате производителя,
 * переводится в знаковый yaw для SET_ANGLE и перед кадром подтверждается через GET_ANGLE.
 * Пользователь может менять границы Pan и Pitch четырёх рядов, но не состав плана:
 * крайние точки остаются кадрами 1 и 7 средних рядов, а кадр 27 всегда направлен в зенит.
 *
 * Значения всегда находятся минимум в 1,5° от опубликованных управляемых границ Luna Ultra
 * (Pan −57…+235°, Pitch −57…+120°). Механический ход шире и безопасной целью не считается.
 */
public final class PanoPlan {

    /** Неизменяемое распределение кадров по горизонтальным рядам: 6 + 7 + 7 + 6. */
    private static final int[] ROW_SHOT_COUNTS = {6, 7, 7, 6};
    private static final int ROWS = 4;
    private static final int MAX_ROW_SHOTS = 7;

    /** Отступ внутрь опубликованных управляемых пределов, °. */
    public static final float EDGE_INSET_DEG = 1.5f;
    /** Pitch +90° is reserved for the last, dedicated zenith frame. */
    public static final float ZENITH_PITCH_DEG = 90f;

    /** Допустимые редактируемые цели: опубликованный диапазон с отступом 1,5°. */
    public static final float MIN_EDITABLE_PAN_DEG = GimbalRangePlan.PAN_MIN + EDGE_INSET_DEG;
    public static final float MAX_EDITABLE_PAN_DEG = GimbalRangePlan.PAN_MAX - EDGE_INSET_DEG;
    public static final float MIN_EDITABLE_PITCH_DEG = GimbalRangePlan.PITCH_MIN + EDGE_INSET_DEG;
    /** Row targets stay below +90° so the fixed zenith remains the final upward target. */
    public static final float MAX_EDITABLE_PITCH_DEG = Math.min(
            GimbalRangePlan.PITCH_MAX - EDGE_INSET_DEG, ZENITH_PITCH_DEG - 0.1f);

    /** Значения плана по умолчанию. */
    public static final float PAN_MIN_DEG = MIN_EDITABLE_PAN_DEG;
    public static final float PAN_MAX_DEG = MAX_EDITABLE_PAN_DEG;
    public static final float PITCH_BOTTOM_ROW_DEG = MIN_EDITABLE_PITCH_DEG;
    public static final float PITCH_TOP_ROW_DEG = -PITCH_BOTTOM_ROW_DEG;
    public static final float ROW_PITCH_STEP_DEG =
            (PITCH_TOP_ROW_DEG - PITCH_BOTTOM_ROW_DEG) / (ROWS - 1);

    private static final float[] DEFAULT_ROW_PITCHES = {
            PITCH_BOTTOM_ROW_DEG,
            PITCH_BOTTOM_ROW_DEG + ROW_PITCH_STEP_DEG,
            PITCH_BOTTOM_ROW_DEG + 2f * ROW_PITCH_STEP_DEG,
            PITCH_TOP_ROW_DEG
    };

    /**
     * Допуск прибытия по измеренным yaw/pitch, °. Точка достигнута, когда два подряд замера
     * GET_ANGLE показали её в этом допуске при grf=0 (гимбал неподвижен).
     */
    public static final float YAW_PITCH_TOLERANCE_DEG = 1.25f;

    /** Запасной допуск для неподвижной измеренной позы; ошибка обязательно пишется в лог. */
    public static final float YAW_PITCH_REST_FALLBACK_DEG = 2.5f;

    /** Измеренное поле зрения одного кадра, °; используется только для оценки перекрытия. */
    public static final float MEASURED_HFOV_DEG = 77.7f;
    public static final float MEASURED_VFOV_DEG = 62.3f;

    /** Одна точка съёмки. */
    public static final class Shot {
        public final int index;
        public final int row;
        /** Номер Pan-позиции внутри ряда, 0…6; у зенита −1. */
        public final int column;
        /** Непрерывный Pan производителя, °. */
        public final float pan;
        /** Pitch SET_ANGLE, °. */
        public final float tilt;
        public final boolean zenith;
        public String uri;

        Shot(int index, int row, int column, float pan, float tilt, boolean zenith) {
            this.index = index;
            this.row = row;
            this.column = column;
            this.pan = pan;
            this.tilt = tilt;
            this.zenith = zenith;
        }

        public String label() {
            return zenith ? "Зенит" : "R" + (row + 1) + " C" + (column + 1);
        }
    }

    private final List<Shot> shots = new ArrayList<Shot>();
    private final float panMin;
    private final float panMax;
    private final float[] rowPitches;
    private final float zenithPitch;
    private final float overlapPercent;

    private PanoPlan(float panMin, float panMax, float[] rowPitches, float zenithPitch) {
        if (!isValidDistribution(panMin, panMax, rowPitches)) {
            throw new IllegalArgumentException("Pan/Pitch distribution is outside the editable manufacturer-safe range");
        }
        this.panMin = panMin;
        this.panMax = panMax;
        this.rowPitches = rowPitches.clone();
        this.zenithPitch = zenithPitch;

        for (int row = 0; row < ROWS; row++) {
            int count = ROW_SHOT_COUNTS[row];
            float pitch = this.rowPitches[row];
            // Змейка: чётные ряды идут от Pan min к Pan max, нечётные — обратно.
            // В 7-кадровых рядах кадры 1 и 7 всегда занимают крайние Pan-позиции.
            boolean forward = (row % 2 == 0);
            for (int step = 0; step < count; step++) {
                int column = forward ? step : count - 1 - step;
                float pan = panMin + (panMax - panMin) * column / (count - 1);
                shots.add(new Shot(shots.size(), row, column, pan, pitch, false));
            }
        }
        // Кадр 27 — отдельная абсолютная цель зенита по центру Pan-диапазона.
        float centerPan = (panMin + panMax) / 2f;
        shots.add(new Shot(shots.size(), ROWS, -1, centerPan, zenithPitch, true));
        overlapPercent = calculateMinimumOverlap();
    }

    /** Производственный план по умолчанию: 27 кадров, ряды 6/7/7/6, затем зенит. */
    public static PanoPlan shot27() {
        return new PanoPlan(PAN_MIN_DEG, PAN_MAX_DEG, DEFAULT_ROW_PITCHES, ZENITH_PITCH_DEG);
    }

    /**
     * План с редактируемой угловой раскладкой при неизменных 27 кадрах.
     * Pitch рядов передаётся снизу вверх; значения должны строго возрастать.
     */
    public static PanoPlan shot27(float panMin, float panMax, float[] rowPitches) {
        return new PanoPlan(panMin, panMax, rowPitches, ZENITH_PITCH_DEG);
    }

    /** Проверяет настройки до их сохранения и построения плана. */
    public static boolean isValidDistribution(float panMin, float panMax, float[] rowPitches) {
        if (!isFinite(panMin) || !isFinite(panMax)
                || panMin < MIN_EDITABLE_PAN_DEG || panMax > MAX_EDITABLE_PAN_DEG
                || panMin >= panMax || rowPitches == null || rowPitches.length != ROWS) {
            return false;
        }
        float previous = Float.NEGATIVE_INFINITY;
        for (float pitch : rowPitches) {
            if (!isFinite(pitch) || pitch < MIN_EDITABLE_PITCH_DEG
                    || pitch > MAX_EDITABLE_PITCH_DEG || pitch <= previous) {
                return false;
            }
            previous = pitch;
        }
        return true;
    }

    private static boolean isFinite(float value) {
        return !Float.isNaN(value) && !Float.isInfinite(value);
    }

    /** Минимальное расчётное перекрытие соседних точек в горизонтальных и вертикальных рядах. */
    private float calculateMinimumOverlap() {
        float worst = 100f;
        for (int count : ROW_SHOT_COUNTS) {
            float step = (panMax - panMin) / (count - 1);
            worst = Math.min(worst, Math.max(0f,
                    (1f - step / MEASURED_HFOV_DEG) * 100f));
        }
        for (int row = 1; row < ROWS; row++) {
            float pitchStep = rowPitches[row] - rowPitches[row - 1];
            float vertical = Math.max(0f, (1f - pitchStep / MEASURED_VFOV_DEG) * 100f);
            worst = Math.min(worst, vertical);
        }
        return worst;
    }

    public List<Shot> shots() { return shots; }
    public int size() { return shots.size(); }
    public int getRows() { return ROWS; }
    public int getColumns() { return MAX_ROW_SHOTS; }
    public int getRowShotCount(int row) { return ROW_SHOT_COUNTS[row]; }
    public float getPanMin() { return panMin; }
    public float getPanMax() { return panMax; }
    public float getRowPitch(int row) { return rowPitches[row]; }
    public float[] getRowPitches() { return rowPitches.clone(); }
    public float getZenithPitch() { return zenithPitch; }
    public int getOverlapPercent() { return Math.round(overlapPercent); }

    /** Непокрытый угол у надира для этой конфигурации, °. */
    public float getNadirGapDegrees() {
        return Math.max(0f, 90f + rowPitches[0] - MEASURED_VFOV_DEG / 2f);
    }

    /** Значение непокрытого угла у надира для заводской раскладки по умолчанию, °. */
    public static float nadirGapDegrees() {
        return Math.max(0f, 90f + PITCH_BOTTOM_ROW_DEG - MEASURED_VFOV_DEG / 2f);
    }
}
