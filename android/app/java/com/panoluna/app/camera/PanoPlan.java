package com.panoluna.app.camera;

import java.util.ArrayList;
import java.util.List;

/**
 * План сферической панорамы из 27 кадров: 6 + 7 + 7 + 6 горизонтальных точек и зенит.
 *
 * Каждая цель — АБСОЛЮТНЫЙ угол. {@code pan} хранится в непрерывной координате Pan
 * производителя (−55,5…+233,5°), {@code tilt} — это pitch команды SET_ANGLE. Перед
 * отправкой pan переводится в знаковый yaw ({@link GimbalRangePlan#yawFromPan}), а перед
 * кадром позиция подтверждается GET_ANGLE, поэтому план не зависит от того, где гимбал
 * оказался после прошлой съёмки.
 *
 * Границы взяты из опубликованных управляемых пределов Luna Ultra
 * (https://onlinemanual.insta360.com/lunaultra/en-us/specs/specs): Pan −57…+235°,
 * Pitch −57…+120°. Цели отступают на 1,5° внутрь этих пределов, чтобы крайние кадры не
 * упирались в упор. Механический ход шире управляемого диапазона и безопасной целью не
 * считается.
 */
public final class PanoPlan {

    /** Сколько кадров в каждом из четырёх горизонтальных рядов: 6 + 7 + 7 + 6. */
    private static final int[] ROW_SHOT_COUNTS = {6, 7, 7, 6};
    private static final int ROWS = 4;
    /** Максимум кадров в ряду: у средних рядов по семь Pan-позиций. */
    private static final int MAX_ROW_SHOTS = 7;

    /** Отступ внутрь опубликованных управляемых пределов, °. */
    public static final float EDGE_INSET_DEG = 1.5f;

    /** Крайние Pan-цели плана: −55,5° и +233,5°. */
    public static final float PAN_MIN_DEG = GimbalRangePlan.PAN_MIN + EDGE_INSET_DEG;
    public static final float PAN_MAX_DEG = GimbalRangePlan.PAN_MAX - EDGE_INSET_DEG;

    /** Нижний ряд: −55,5°, то есть 1,5° от опубликованного предела Pitch −57°. */
    public static final float PITCH_BOTTOM_ROW_DEG = GimbalRangePlan.PITCH_MIN + EDGE_INSET_DEG;
    /** Верхний ряд симметричен нижнему; опубликованный предел Pitch +120° планом не используется. */
    public static final float PITCH_TOP_ROW_DEG = -PITCH_BOTTOM_ROW_DEG;
    /** Шаг Pitch между соседними рядами: (55,5 − (−55,5)) / 3 = 37°. */
    public static final float ROW_PITCH_STEP_DEG =
            (PITCH_TOP_ROW_DEG - PITCH_BOTTOM_ROW_DEG) / (ROWS - 1);
    /** Зенитный кадр 27 — отдельная цель вне горизонтальной сетки. */
    public static final float ZENITH_PITCH_DEG = 90f;

    /**
     * Допуск прибытия по измеренным yaw/pitch, °. Точка достигнута, когда два подряд замера
     * GET_ANGLE показали её в этом допуске при grf=0 (гимбал неподвижен).
     */
    public static final float YAW_PITCH_TOLERANCE_DEG = 1.25f;

    /**
     * Запасной допуск прибытия, °. Если гимбал по GET_ANGLE стоит (grf=0 и поза не меняется),
     * но остановился чуть вне основного допуска, кадр снимается, а измеренная ошибка пишется в
     * лог. Расчётных позиций здесь нет: принимаются только углы, прочитанные с камеры.
     */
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
    private final float overlapPercent;

    private PanoPlan() {
        for (int row = 0; row < ROWS; row++) {
            int count = ROW_SHOT_COUNTS[row];
            float pitch = PITCH_BOTTOM_ROW_DEG + row * ROW_PITCH_STEP_DEG;
            // Змейка: чётные ряды идут от PAN_MIN к PAN_MAX, нечётные — обратно. Крайние
            // Pan-цели всегда остаются кадрами 1 и 7 среднего ряда, пять точек между ними
            // распределены равномерно.
            boolean forward = (row % 2 == 0);
            for (int step = 0; step < count; step++) {
                int column = forward ? step : count - 1 - step;
                float pan = PAN_MIN_DEG + (PAN_MAX_DEG - PAN_MIN_DEG) * column / (count - 1);
                shots.add(new Shot(shots.size(), row, column, pan, pitch, false));
            }
        }
        // Кадр 27 — зенит: отдельная абсолютная цель, а не продолжение верхнего ряда.
        float centerPan = (PAN_MIN_DEG + PAN_MAX_DEG) / 2f;
        shots.add(new Shot(shots.size(), ROWS, -1, centerPan, ZENITH_PITCH_DEG, true));
        overlapPercent = calculateMinimumOverlap();
    }

    /** Производственный план: 6 + 7 + 7 + 6 кадров по сфере плюс зенит, всего 27. */
    public static PanoPlan shot27() {
        return new PanoPlan();
    }

    /**
     * Минимальное расчётное перекрытие соседних кадров, %.
     *
     * Считается по худшему ряду: в 7-кадровых рядах шаг Pan равен 289 / 6 ≈ 48,17°,
     * в 6-кадровых — 289 / 5 = 57,8°, поэтому горизонтально хуже всего крайние ряды.
     * Вертикальный шаг 37° при VFOV 62,3° даёт около 40,6% перекрытия.
     */
    private float calculateMinimumOverlap() {
        float worst = 100f;
        for (int count : ROW_SHOT_COUNTS) {
            float step = (PAN_MAX_DEG - PAN_MIN_DEG) / (count - 1);
            worst = Math.min(worst, Math.max(0f, (1f - step / MEASURED_HFOV_DEG) * 100f));
        }
        float vertical = Math.max(0f, (1f - ROW_PITCH_STEP_DEG / MEASURED_VFOV_DEG) * 100f);
        return Math.min(worst, vertical);
    }

    public List<Shot> shots() { return shots; }

    public int size() { return shots.size(); }

    public int getRows() { return ROWS; }

    /** Максимум кадров в горизонтальном ряду. */
    public int getColumns() { return MAX_ROW_SHOTS; }

    public int getOverlapPercent() { return Math.round(overlapPercent); }

    /**
     * Насколько надр остаётся непокрытым, °.
     *
     * Нижний край кадра нижнего ряда доходит до −55,5 − 62,3/2 ≈ −86,65°, поэтому около
     * 3,35° вокруг надира не покрыты. Пробел принят намеренно: план обязан остаться ровно
     * из 27 кадров, а 28-й кадр у надира изменил бы заданную сетку.
     */
    public static float nadirGapDegrees() {
        return Math.max(0f, 90f + PITCH_BOTTOM_ROW_DEG - MEASURED_VFOV_DEG / 2f);
    }
}
