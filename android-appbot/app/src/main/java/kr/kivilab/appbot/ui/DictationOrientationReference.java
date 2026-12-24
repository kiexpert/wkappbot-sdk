package kr.kivilab.appbot.ui;

/** Projects a small virtual orientation reference, NOT a physical room or source.
 * Input is the current displayed-screen frame relative to the session-start device
 * frame; inverse rotation views a fixed reference cuboid from the current device.
 * Units and perspective distance are purely graphic, never metres.
 */
final class DictationOrientationReference {
    private static final double[] DIMENSIONS = {.8, .55, .35};
    private static final int[][] EDGES = {
        {0,1},{0,2},{0,4},{1,3},{1,5},{2,3},{2,6},{3,7},{4,5},{4,6},{5,7},{6,7}
    };
    static int edgeCount() { return EDGES.length; }
    static int edgeStart(int i) { return EDGES[i][0]; }
    static int edgeEnd(int i) { return EDGES[i][1]; }

    private DictationOrientationReference() {}

    /** 8 interleaved x/y pairs in a bounded graphic coordinate space, or null.
     * No acoustic input, target, heading, calibration, position or range is inferred.
     */
    static float[] project(float x, float y, float z, float w) {
        double norm = Math.sqrt((double)x*x + (double)y*y + (double)z*z + (double)w*w);
        if (!Double.isFinite(norm) || Math.abs(norm - 1) > .03) return null;
        // Inverse unit quaternion: baseline vector expressed in the current frame.
        double qx=-x/norm, qy=-y/norm, qz=-z/norm, qw=w/norm;
        float[] points = new float[16];
        for (int i=0; i<8; i++) {
            double vx = DIMENSIONS[0] * ((i&1)==0 ? -1 : 1);
            double vy = DIMENSIONS[1] * ((i&2)==0 ? -1 : 1);
            double vz = DIMENSIONS[2] * ((i&4)==0 ? -1 : 1);
            double tx=2*(qy*vz-qz*vy), ty=2*(qz*vx-qx*vz), tz=2*(qx*vy-qy*vx);
            double rx=vx+qw*tx+qy*tz-qz*ty;
            double ry=vy+qw*ty+qz*tx-qx*tz;
            double rz=vz+qw*tz+qx*ty-qy*tx;
            // Virtual graphic camera distance keeps every rotated corner in front.
            double scale = 2 / (3-rz);
            points[2*i]=(float)(rx*scale);
            points[2*i+1]=(float)(-ry*scale);
        }
        return points;
    }
}
