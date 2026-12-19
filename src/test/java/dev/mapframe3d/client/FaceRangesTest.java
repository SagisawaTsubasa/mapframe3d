package dev.mapframe3d.client;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FaceRangesTest {
    @Test void staticRunsUseFinalCornersAndCurrentMainViewOnly() {
        var data = ByteBuffer.allocate(8193*64).order(ByteOrder.nativeOrder());
        for (int q=0; q<8193; q++) {
            int at = data.position();
            face(data,3,-5,q);
            if (q >= 4096) for (int i = at; i < data.position(); i += 16)
                data.putFloat(i,data.getFloat(i)+20);
        }
        // The last baked strip spans the view even though its origin is outside.
        data.putFloat(8192*64,0).putFloat(8192*64+48,0);
        var view = new Matrix4f().perspective(1,1,.05f,100);
        assertEquals(8193,FaceRanges.pack(data.array().clone(),16).select(view));
        var ranges = FaceRanges.pack(data.array(),16,null,true);
        assertEquals(4097,ranges.select(view));
        assertEquals(4096,ranges.clippedMain());
        assertEquals(8193,ranges.select(view,false,false,true));
        assertEquals(4096,ranges.clippedMain());
        assertEquals(4097,ranges.select(new Matrix4f(view).translate(-20,0,0)));
        assertEquals(8193,ranges.select(new Matrix4f().perspective(1,10,.05f,100)));
        assertEquals(0,ranges.clippedMain());
    }

    @Test void packingBoundsFollowThePermutationAcrossUnalignedBands() {
        var data = ByteBuffer.allocate(9000*64).order(ByteOrder.nativeOrder());
        for (int q=0; q<9000; q++) {
            int at = data.position();
            face(data,3,q%2==0 ? -8 : -4,q);
            if (q%2==0) for (int i=at; i<data.position(); i+=16)
                data.putFloat(i,data.getFloat(i)+30);
        }
        var ranges = FaceRanges.pack(data.array(),16,null,true);
        var view = new Matrix4f().perspective(1,1,.05f,100);
        assertEquals(9000 - 4500/256*256,ranges.select(view));
        assertEquals(9000,ranges.select(view,false,true,true));
    }

    @Test void coveredFaceIsSkippedOnlyOutsideACompleteCubeWithOpaqueDepth() {
        assertFalse(CutoutCoverage.solidPatch(new int[]{-1, 0x7fffffff}));
        assertTrue(CutoutCoverage.solidPatch(new int[]{-1, 0x80000000}));
        for (int variant = 0; variant < 5; variant++) {
            var data = ByteBuffer.allocate(7*64).order(ByteOrder.nativeOrder());
            for (int d : new int[]{1,-1,2,-2,3,-3}) face(data, d, d < 0 ? 0 : 1, -1);
            face(data,3,0,-1); // A neighbour facing us through the cube
            if (variant == 1) data.putFloat(0,.75f);
            if (variant == 2) data.put(15,(byte)127);
            var coverage = new CutoutCoverage(1,variant == 3 ? 2 : 1,-1);
            for (int q = variant == 4 ? 1 : 0; q < 7; q++) coverage.consider(data,q,16,12);
            var ranges = FaceRanges.pack(data.array(),16,coverage);
            var outside = new Matrix4f().perspective(1,1,.05f,100).translate(-.5f,-.5f,-5);
            assertEquals(ranges.select(outside) - (variant == 0 ? 1 : 0),ranges.select(outside,true));
            var inside = new Matrix4f().perspective(1,1,.05f,100).translate(-.5f,-.5f,-.5f);
            assertEquals(ranges.select(inside),ranges.select(inside,true));
            var shadow = new Matrix4f().ortho(-2,2,-2,2,.05f,10);
            assertEquals(ranges.select(shadow),ranges.select(shadow,true));
        }
    }

    private static void face(ByteBuffer buffer, int direction, float plane, int id) {
        int axis = Math.abs(direction)-1;
        for (int k : direction < 0 ? new int[]{0,2,3,1} : new int[]{0,1,3,2}) {
            var vertex = new Vector3f();
            vertex.setComponent(axis, plane);
            vertex.setComponent((axis+1)%3, k & 1);
            vertex.setComponent((axis+2)%3, k >> 1);
            buffer.putFloat(vertex.x).putFloat(vertex.y).putFloat(vertex.z).putInt(id);
        }
    }

    @Test void twoSidedShadowRequiresClosedCubesOnBothSidesAndNeverDropsExteriorWindings() {
        for (int variant = 0; variant < 4; variant++) {
            var data = ByteBuffer.allocate(12*64).order(ByteOrder.nativeOrder());
            for (int i = 0; i < 2; i++) {
                for (int d : new int[]{1,-1,2,-2,3,-3}) {
                    int start = data.position();
                    face(data,d,d < 0 ? 0 : 1,-1);
                    for (int v = start; v < data.position(); v += 16)
                        data.putFloat(v,data.getFloat(v)+i);
                }
            }
            var coverage = new CutoutCoverage(1,1,variant == 1 ? -1 : 12);
            if (variant == 2) data.put(2*64+15,(byte)0); // open first cube
            if (variant == 3) data.putShort(8*64+12,(short)42); // material override in second cube
            for (int q = 0; q < 12; q++) coverage.consider(data,q,16,12);
            var ranges = FaceRanges.pack(data.array(),16,coverage);
            var light = new Matrix4f().ortho(-3,3,-3,3,.05f,10).translate(0,0,-5);
            assertEquals(variant == 0 ? 10 : 12,ranges.select(light,true,false,true));
            assertEquals(12,ranges.select(light,false,false,true));
            assertEquals(12,ranges.select(light,true,false,false));
            assertEquals(12,ranges.select(light.translate(0,0,5),true,false,true));
        }
    }

    @Test void stablePackingKeepsEveryVertexAndBothWindings() {
        var data = ByteBuffer.allocate(6*64).order(ByteOrder.nativeOrder());
        for (int dir : new int[]{1,-1,2,-2,3,-3}) face(data, dir, 0, dir);
        var ranges = FaceRanges.pack(data.array(),16);
        for (int i = 0; i < 6; i++) {
            int dir = i < 3 ? i-3 : i-2;
            for (int v = 0; v < 4; v++) assertEquals(dir,data.getInt(i*64+v*16+12));
            assertEquals(dir, FaceRanges.direction(data,i*64,16));
        }
        var light = new Matrix4f().ortho(-2,2,-2,2,0.01F,100).rotateX(0.3F).rotateY(0.5F);
        assertEquals(3,ranges.select(light));
        assertEquals(3,ranges.select(light.scale(-1,1,1)));
    }

    @Test void perspectiveSelectionNeverDropsAProjectedFrontFace() {
        var data = ByteBuffer.allocate(36*64).order(ByteOrder.nativeOrder());
        for (int d : new int[]{1,-1,2,-2,3,-3})
            for (int p = -3; p < 3; p++) face(data, d, p/2F, d);
        var ranges = FaceRanges.pack(data.array(),16);
        var random = new Random(17);
        for (int iteration = 0; iteration < 128; iteration++) {
            var clip = new Matrix4f().perspective(1,1,0.05F,100).translate(0,0,-6)
                .rotateXYZ(random.nextFloat()*6,random.nextFloat()*6,random.nextFloat()*6);
            int fronts = 0;
            for (int q = 0; q < 36; q++) {
                Vector3f[] points = new Vector3f[3];
                for (int v = 0; v < 3; v++) {
                    int i = q*64+v*16;
                    points[v] = clip.transformProject(new Vector3f(data.getFloat(i),data.getFloat(i+4),data.getFloat(i+8)));
                }
                if (points[1].sub(points[0]).cross(points[2].sub(points[0])).z > 0) fronts++;
            }
            assertEquals(fronts, ranges.select(clip));
        }
    }

    @Test void ambiguousFacesAreRetainedAndTransparentLayersAreNeverPermuted() {
        var bytes = ByteBuffer.allocate(64).order(ByteOrder.nativeOrder());
        face(bytes,-3,-1,42);
        bytes.putFloat(8,-0.5F);
        assertEquals(0,FaceRanges.direction(bytes,0,16));
        assertEquals(1,FaceRanges.pack(bytes.array(),16).select(new Matrix4f()));
        var layer = new BoardGeometry.Layer(1,16,new byte[1024*16],new Vector3f[256],null);
        assertNull(layer.prepareUpload().ranges());
    }
}
