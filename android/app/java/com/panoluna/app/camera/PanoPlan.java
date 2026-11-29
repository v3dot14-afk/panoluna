package com.panoluna.app.camera;

import java.util.ArrayList;
import java.util.List;

/**
 * План  съёмки сферической панорамы.
 *
 * План приложения — сетка из 4 рядов по 6 кадров, два дополнительных кадра у стыка
 * средних рядов и отдельный кадр зенита = 27 кадров. Объектив 1x Luna Ultra (измеренный
 * горизонтальный угол 77,7°, вертикальный ~62,3° в формате 4:3).
 *
 * Ряды идут снизу вверх, направление движения чередуется (серпентина), поэтому гимбал
 * никогда не разворачивается на 360°: переход от кадра к кадру — всегда шаг, а не полный круг.
 *
 * План — чистая модель данных: он не отправляет команды камере и не содержит
 * генераторов файлов внешних программ.
 *
 * Координаты pan — виртуальные градусы плана внутри измеренного хода гимбала; они не
 * считываются с камеры и должны интерпретироваться вместе с оценкой позиции Gimbal.
 */
public final class PanoPlan {

    /**
     * Физический ход гимбала Luna Ultra: -57°…+235° (292°, меньше полного круга).
     * Замер apatassini на реальной камере: ricentraggio относителен стороне, но
     * абсолютный диапазон именно такой.
     */
    public static final float PAN_MIN_DEG = -57f;
    public static final float PAN_MAX_DEG = 235f;

    /** Номинальный допуск у надира и небольшой запас на погрешность измерения GET_ANGLE. */
    public static final float LOWER_ROW_TILT_TOLERANCE_DEG = 3f;
    public static final float LOWER_ROW_TILT_MEASUREMENT_MARGIN_DEG = 0.25f;
    public static final float LOWER_ROW_TILT_EFFECTIVE_TOLERANCE_DEG =
            LOWER_ROW_TILT_TOLERANCE_DEG + LOWER_ROW_TILT_MEASUREMENT_MARGIN_DEG;

    /** Точка плана. Углы в градусах: pan (горизонт), tilt (наклон). */
    public static final class Shot {
        public final int index;
        public final int row;
        public final int column;
        public final float pan;
        public final float tilt;
        public final boolean zenith;
        public String uri;

        Shot(int index, int row, int column, float pan, float tilt) {
            this(index, row, column, pan, tilt, false);
        }

        Shot(int index, int row, int column, float pan, float tilt, boolean zenith) {
            this.index = index;
            this.row = row;
            this.column = column;
            this.pan = pan;
            this.tilt = tilt;
            this.zenith = zenith;
        }

        public String label() {
            if (zenith) {
                return "Зенит";
            }
            return "R" + (row + 1) + (column < 0 ? " C-extra" : " C" + (column + 1));
        }
    }

    private final List<Shot> shots = new ArrayList<Shot>();
    private final int rows;
    private final int columns;
    private final float tiltTop;
    private final float tiltBottom;
    private final int overlapPercent;

    public PanoPlan(int rows, int columns, float tiltBottom, float tiltTop) {
        this.rows = Math.max(1, Math.min(12, rows));
        this.columns = Math.max(1, Math.min(24, columns));
        this.tiltBottom = tiltBottom;
        this.tiltTop = tiltTop;
        // Перекрёстие вычисляется из реальной геометрии сетки и измеренного FOV, а не
        // задаётся числом: метка всегда соответствует тем координатам, которые высылает план.
        this.overlapPercent = computeOverlapPercent();
        build();
    }

    /**
     * Базовый план из 24 кадров: 4 ряда x 6 столбцов, полное покрытие сферы.
     *
     * Почему 24, а не 19 как во встроенном режиме камеры. Структура «3 ряда + зенит»
     * (18 + 1 = 19) верна по идее, но при вертикальном FOV 62.3° три ряда дают шаг
     * 58.9° и перекрытие всего 5.5% — PTGui почти наверняка не сошьёт ряды. Четыре
     * ряда дают шаг 39.2° и перекрытие 37%, при том же числе кадров на круг получается
     * 4x6 = 24 — надёжно и без лишних снимков.
     *
     * tilt от -58.85° до +58.85°: при расчётном VFOV 62.3° края поля зрения лишь
     * касаются полюсов. Для реальных файлов это не даёт запаса у зенита/надира, поэтому
     * shot27 добавляет отдельную верхнюю точку. Надир пользователь считает достаточным.
     */
    public static PanoPlan shot24() {
        float tiltSpan = 180f - MEASURED_VFOV_DEG;
        return new PanoPlan(4, 6, -tiltSpan / 2f, tiltSpan / 2f);
    }

    /**
     * План из 26 кадров: базовая сетка 4x6 плюс кадр в каждом из двух средних рядов.
     *
     * Дополнительные точки расположены посередине между двумя крайними pan-точками
     * у стороны PAN_MIN_DEG. Во втором ряду кадр вставлен перед крайним положением,
     * в третьем — сразу после него. Так увеличивается перекрытие именно у перехода
     * R2 -> R3, не меняя точки остальных рядов и сохраняя проход змейкой.
     */
    public static PanoPlan shot26() {
        PanoPlan base = shot24();
        List<Shot> regularShots = new ArrayList<Shot>(base.shots);
        base.shots.clear();

        float innerPan = PAN_MIN_DEG
                + (PAN_MAX_DEG - PAN_MIN_DEG) / (base.columns - 1);
        float extraPan = (PAN_MIN_DEG + innerPan) / 2f;
        for (int row = 0; row < base.rows; row++) {
            for (Shot shot : regularShots) {
                if (shot.row != row) {
                    continue;
                }
                base.shots.add(new Shot(base.shots.size(), shot.row, shot.column,
                        shot.pan, shot.tilt));
                if ((row == 1 && shot.column == 1) || (row == 2 && shot.column == 0)) {
                    base.shots.add(new Shot(base.shots.size(), row, -1, extraPan, shot.tilt));
                }
            }
        }
        return base;
    }

    /**
     * План из 27 кадров: обычные 26 точек плюс отдельный кадр прямо в зенит.
     *
     * Цель кадра — вверх (pitch +90°); это команда плана, а не подтверждение, что угол
     * механически достижим на каждой прошивке/устройстве. В ANGLE_FEEDBACK кадр будет снят
     * только после проверки фактических yaw/pitch через GET_ANGLE. Добавляется после сетки,
     * в направлении центрального pan-столбца, чтобы перекрыть верхний ряд. Надирный кадр
     * не добавляется: нижний край пользователь считает достаточным.
     */
    public static PanoPlan shot27() {
        PanoPlan plan = shot26();
        float panStep = (PAN_MAX_DEG - PAN_MIN_DEG) / (plan.columns - 1);
        float zenithPan = PAN_MIN_DEG + 2f * panStep;
        plan.shots.add(new Shot(plan.shots.size(), plan.rows, -1,
                zenithPan, 90f, true));
        return plan;
    }

    /**
     * Строит план ВНУТРИ физического хода гимбала, а не по кругу 0..360.
     *
     * Гимбал Luna Ultra ходит от -57° до +235° — это 292°, меньше полного круга.
     * План вида pan = 0/60/120/180/240/300 упирается в предел на четвёртом кадре:
     * 240° и 300° недостижимы, и панорама обрывается (наблюдалось на камере).
     *
     * Поэтому все кадры раскладываются внутри хода как равномерная сетка. Шаг pan
     * не обязан быть ровно 360/столбцы: важно, чтобы сектор покрывался с перекрытием,
     * а лишние градусы хода — это запас, а не ошибка.
     */
    private void build() {
        shots.clear();
        int index = 0;
        float span = PAN_MAX_DEG - PAN_MIN_DEG;
        // Столбцы раскладываются на ВЕСЬ ход: между соседними створками gap = span/(n-1).
        // При 6 столбцах это 292/5 = 58,4°, а полный охват = 292 + 77,7 (FOV) = 369,7°,
        // то есть круг 360° покрывается с запасом 9,7°. Перекрытие 1-58,4/77,7 = 25%.
        float panStep = columns <= 1 ? 0f : span / (columns - 1);
        for (int row = 0; row < rows; row++) {
            float tilt = position(tiltBottom, tiltTop, rows, row);
            boolean forward = (row % 2 == 0);
            for (int step = 0; step < columns; step++) {
                int column = forward ? step : (columns - 1 - step);
                // Первый столбец — на нижнем пределе хода, последний — на верхнем пределе.
                float pan = clampPan(PAN_MIN_DEG + panStep * column);
                shots.add(new Shot(index++, row, column, pan, tilt));
            }
        }
    }

    /** Ограничивает pan физическим ходом гимбала. */
    private static float clampPan(float pan) {
        if (pan < PAN_MIN_DEG) {
            return PAN_MIN_DEG;
        }
        return Math.min(pan, PAN_MAX_DEG);
    }

    private static float position(float start, float end, int count, int index) {
        if (count <= 1) {
            return (start + end) / 2f;
        }
        return start + (end - start) * index / (count - 1);
    }

    /**
     * Минимальное реальное перекрытие (%) между соседними кадрами по горизонтали и вертикали.
     * Горизонтальный шаг равен фактическому покрытию хода гимбала между крайними
     * столбцами: (PAN_MAX_DEG-PAN_MIN_DEG)/(столбцы-1). Вертикальный шаг —
     * (tiltTop-tiltBottom)/(ряды-1). Перекрытие = 1 - шаг/FOV; возвращается меньшее
     * из горизонтального и вертикального значений — наихудшее перекрытие сетки.
     */
    private int computeOverlapPercent() {
        float panStep = columns <= 1 ? 0f
                : (PAN_MAX_DEG - PAN_MIN_DEG) / (columns - 1);
        float tiltSpan = tiltTop - tiltBottom;
        float tiltStep = (rows <= 1) ? 0f : tiltSpan / (rows - 1);
        int horizontal = (panStep > 0f && panStep < MEASURED_HFOV_DEG)
                ? (int) Math.round((1f - panStep / MEASURED_HFOV_DEG) * 100f) : 0;
        int vertical = (tiltStep > 0f && tiltStep < MEASURED_VFOV_DEG)
                ? (int) Math.round((1f - tiltStep / MEASURED_VFOV_DEG) * 100f) : 0;
        int min = Math.min(horizontal, vertical);
        return Math.max(10, Math.min(60, min));
    }

    public List<Shot> shots() {
        return shots;
    }

    public int size() {
        return shots.size();
    }

    public int getRows() {
        return rows;
    }

    public int getColumns() {
        return columns;
    }

    public int getOverlapPercent() {
        return overlapPercent;
    }

    public float getTiltTop() {
        return tiltTop;
    }

    public float getTiltBottom() {
        return tiltBottom;
    }

    /** Горизонтальный шаг между соседними точками по фактическому ходу гимбала (градусы). */
    public float getPanStep() {
        return columns <= 1 ? 0f : (PAN_MAX_DEG - PAN_MIN_DEG) / (columns - 1);
    }

    /**
     * Горизонтальный угол поля зрения объектива 1x в формате 4:3, измерен на Luna Ultra
     * относительно горизонта: 77,7 градуса, а не заявленные каталогом 81,7.
     */
    public static final float MEASURED_HFOV_DEG = 77.7f;

    /** Соответствующий вертикальный угол поля зрения, в 4:3. */
    public static final float MEASURED_VFOV_DEG = 62.3f;

    /** Приведённый эквивалент фокусного расстояния 35 мм, дающий измеренный угол, для полнокадрового формата 4:3. */
    public static final float EQUIVALENT_FOCAL_MM = 21.5f;

}
