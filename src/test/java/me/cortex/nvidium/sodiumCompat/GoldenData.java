package me.cortex.nvidium.sodiumCompat;

/**
 * Golden XHFP bytes written by the real Iris 1.7.6 encoder ({@code XHFPTerrainVertex.write} from
 * iris-1.7.6+mc1.20.1.jar, sha1 880c0b9c...) for {@link #input()}, generated offline (encoder run outside Minecraft with
 * a stubbed GlVertexFormat). Per vertex: the u32 words at byte offsets 0, 4, 8, 12, 16, 20, 32, 36 (tangent/normal at
 * 24/28 are recomputed on the GPU and not compared).
 */
final class GoldenData {
    static final int[] V0 = {0x2D090196, 0x00000199, 0xFF102030, 0x40010FCD, 0x0503F0F0, 0x445716E8, 0xFFFF04D2, 0x0700E034};
    static final int[] V1 = {0x2D0901C0, 0x00000000, 0x80FFFFFF, 0x40019E03, 0x05030808, 0x445716E8, 0xFFFF04D2, 0x0700E0E0};
    static final int[] V2 = {0x2D9881C0, 0x3AE00000, 0x00405060, 0xC8AD9E03, 0x05038037, 0x445716E8, 0xFFFF04D2, 0x07EC20E0};
    static final int[] V3 = {0x2D988196, 0x3AE00199, 0xC0123456, 0xC8AD0FCD, 0x0503F008, 0x445716E8, 0xFFFF04D2, 0x07EC2034};

    static final class Input {
        final float[] xyz = {4.7f, 10.0f, 14.5f, 6.0f, 10.0f, 14.5f, 6.0f, 9.0f, 14.81f, 4.7f, 9.0f, 14.81f};
        final float[] uv = {0.1234f, 0.5f, 0.2345f, 0.5f, 0.2345f, 0.5678f, 0.1234f, 0.5678f};
        final int[] light = {0x00F000F0, 0, 0x00800037, 0x00F00008};
        final int[] color = {0xFF102030, 0x80FFFFFF, 0x00405060, 0xC0123456};
        /** BlockContextHolder.localPos (world block coordinates) */
        final int[] world = {-11, 73, 30};
        final short blockId = 1234;
        final short renderType = -1;
        final int lightValue = 7;
        /** Sodium Material(pass, AlphaCutoffParameter.ONE_TENTH, mipped = true).bits() */
        final int materialBits = 3;
        final int section = 5;
    }

    static Input input() {
        return new Input();
    }

    private GoldenData() {}
}
