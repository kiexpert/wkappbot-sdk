package kr.kivilab.appbot.ui;

/** Projects a centered virtual orientation plane, NOT a physical room or source.
 * Input maps the current displayed-screen frame into a session reference frame.
 * The reference frame is horizontal only for a gravity-referenced producer;
 * otherwise this is a neutral screen-baseline graphic. Inverse rotation views
 * a fixed reference plane from the current device.
 * Units and perspective distance are purely graphic, never metres.
 */
final class DictationOrientationReference {
    // Fixed screen-baseline rectangle, divided into thirds. No centre marker or
    // centre-crossing reticle; the subdivisions describe graphic perspective only.
    private static final double[] X = {-1, -1.0/3, 1.0/3, 1};
    private static final double[] Y = {-.55, -.55/3, .55/3, .55};
    private static final int[][] EDGES = {
        {0,3},{4,7},{8,11},{12,15},{0,12},{1,13},{2,14},{3,15}
    };
    static int edgeCount() { return EDGES.length; }
    static int edgeStart(int i) { return EDGES[i][0]; }
    static int edgeEnd(int i) { return EDGES[i][1]; }

    private DictationOrientationReference() {}

    /** 16 interleaved x/y pairs in a bounded graphic coordinate space, or null.
     * No acoustic input, target, heading, calibration, position or range is inferred.
     */
    static float[] project(float x, float y, float z, float w) {
        double norm = Math.sqrt((double)x*x + (double)y*y + (double)z*z + (double)w*w);
        if (!Double.isFinite(norm) || Math.abs(norm - 1) > .03) return null;
        // Inverse unit quaternion: baseline vector expressed in the current frame.
        double qx=-x/norm, qy=-y/norm, qz=-z/norm, qw=w/norm;
        float[] points = new float[32];
        for (int i=0; i<16; i++) {
            double vx = X[i%4];
            double vy = Y[i/4];
            double vz = 0;
            double tx=2*(qy*vz-qz*vy), ty=2*(qz*vx-qx*vz), tz=2*(qx*vy-qy*vx);
            double rx=vx+qw*tx+qy*tz-qz*ty;
            double ry=vy+qw*ty+qz*tx-qx*tz;
            double rz=vz+qw*tz+qx*ty-qy*tx;
            // Virtual graphic camera distance keeps every rotated reference point in front.
            double scale = 2 / (3-rz);
            points[2*i]=(float)(rx*scale);
            points[2*i+1]=(float)(-ry*scale);
        }
        // At edge-on orientation the perspective plane degenerates to a line.
        // Hide that decoration instead of displaying an ambiguous line.
        double area = 0;
        int[] corners = {0,3,15,12};
        for (int i=0;i<corners.length;i++) {
            int a=2*corners[i], b=2*corners[(i+1)%corners.length];
            area += points[a]*points[b+1] - points[a+1]*points[b];
        }
        return Math.abs(area) < .12 ? null : points;
    }
}
