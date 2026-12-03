package com.panoluna.app.camera;

/**
 * Manufacturer working envelope for Luna Ultra/Pro, with guarded MOVE survey targets.
 * Source: https://onlinemanual.insta360.com/lunaultra/en-us/specs/specs
 * The Pan/yaw wrap mapping is derived from the published 292-degree Pan span and the
 * signed GET_ANGLE yaw representation; live survey logs the converted coordinates for review.
 */
public final class GimbalRangePlan {
    public static final float PAN_MIN = -57f;
    public static final float PAN_MAX = 235f;
    public static final float PITCH_MIN = -57f;
    public static final float PITCH_MAX = 120f;
    public static final float ROLL_MIN = -50f;
    public static final float ROLL_MAX = 50f;
    public static final float EDGE_MARGIN = 5f;
    public static final float SAFE_PAN_MIN = PAN_MIN + EDGE_MARGIN;
    public static final float SAFE_PAN_MAX = PAN_MAX - EDGE_MARGIN;
    public static final float SAFE_PITCH_MIN = PITCH_MIN + EDGE_MARGIN;
    public static final float SAFE_PITCH_MAX = PITCH_MAX - EDGE_MARGIN;

    private GimbalRangePlan() { }

    /**
     * Convert the manufacturer's continuous Pan coordinate (-57...235) to the signed yaw used
     * by SET_ANGLE and reported by GET_ANGLE. Pan above 180 degrees wraps to a negative yaw,
     * so the plan can address the full published Pan span with one absolute command.
     */
    public static float yawFromPan(float pan) {
        if (pan < PAN_MIN || pan > PAN_MAX) {
            throw new IllegalArgumentException("Pan outside manufacturer range");
        }
        return pan > 180f ? pan - 360f : pan;
    }

    /**
     * Convert GET_ANGLE yaw (signed, wrapped at ±180°) back to the manufacturer's continuous
     * Pan coordinate. The yaw interval -125...-57 has no Pan counterpart: it is the surveyed
     * inaccessible wrap gap of the Pan axis, so it is rejected instead of being guessed.
     */
    public static float panFromYaw(float yaw) {
        if (yaw < -180f || yaw > 180f) throw new IllegalArgumentException("yaw outside signed range");
        if (yaw <= PAN_MAX - 360f) return yaw + 360f;
        if (yaw >= PAN_MIN) return yaw;
        throw new IllegalArgumentException("yaw is inside the surveyed unreachable wrap gap");
    }

    public static boolean isSafePose(float yaw, float pitch) {
        try {
            float pan = panFromYaw(yaw);
            return pan >= SAFE_PAN_MIN && pan <= SAFE_PAN_MAX
                    && pitch >= SAFE_PITCH_MIN && pitch <= SAFE_PITCH_MAX;
        } catch (IllegalArgumentException gap) {
            return false;
        }
    }

    /** Unwrap one GET_ANGLE yaw delta to its shortest signed change. */
    public static float unwrapDelta(float previousYaw, float currentYaw) {
        float delta = currentYaw - previousYaw;
        if (delta > 180f) delta -= 360f;
        else if (delta < -180f) delta += 360f;
        return delta;
    }

    /** Return the measured continuous Pan after an unwrapped yaw sample. */
    public static float nextPan(float previousPan, float previousYaw, float currentYaw) {
        return previousPan + unwrapDelta(previousYaw, currentYaw);
    }

    /** Eight alternating one-axis targets: both working edges and four baseline returns. */
    public static float[] surveyTargets(float baselinePan, float baselinePitch) {
        if (baselinePan <= SAFE_PAN_MIN + EDGE_MARGIN
                || baselinePan >= SAFE_PAN_MAX - EDGE_MARGIN
                || baselinePitch <= SAFE_PITCH_MIN + EDGE_MARGIN
                || baselinePitch >= SAFE_PITCH_MAX - EDGE_MARGIN) {
            throw new IllegalArgumentException("baseline too close to a working edge");
        }
        return new float[] {
                SAFE_PAN_MIN, baselinePitch,
                baselinePan, baselinePitch,
                SAFE_PAN_MAX, baselinePitch,
                baselinePan, baselinePitch,
                baselinePan, SAFE_PITCH_MIN,
                baselinePan, baselinePitch,
                baselinePan, SAFE_PITCH_MAX,
                baselinePan, baselinePitch
        };
    }
}
