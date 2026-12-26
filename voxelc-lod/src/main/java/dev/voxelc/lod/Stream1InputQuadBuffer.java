package dev.voxelc.lod;

import dev.voxelc.schema.layout.GeneralQuadLayout;
import dev.voxelc.schema.layout.QuadDirection;
import java.util.Arrays;

/**
 * Reusable primitive Structure-of-Arrays buffer for per-cell Stream 1 input quads, avoiding boxed
 * per-quad heap allocations during background section extraction.
 */
public final class Stream1InputQuadBuffer {

    float[] p0x, p0y, p0z, p1x, p1y, p1z, p3x, p3y, p3z;
    int[] renderLayer,
            alphaCutoffMode,
            packedColor,
            cutoutMaskId,
            bakedShadeWord,
            bakedLightWord,
            materialId;
    boolean[] emissive;
    QuadDirection[] cardinalHint;
    float[] uvOriginU, uvOriginV, uvAxisUU, uvAxisUV, uvAxisVU, uvAxisVV;
    int size;

    /** Creates a buffer sized to {@code initialCapacity} (at least 16). */
    public Stream1InputQuadBuffer(int initialCapacity) {
        int cap = Math.max(16, initialCapacity);
        p0x = new float[cap];
        p0y = new float[cap];
        p0z = new float[cap];
        p1x = new float[cap];
        p1y = new float[cap];
        p1z = new float[cap];
        p3x = new float[cap];
        p3y = new float[cap];
        p3z = new float[cap];
        renderLayer = new int[cap];
        alphaCutoffMode = new int[cap];
        packedColor = new int[cap];
        cutoutMaskId = new int[cap];
        bakedShadeWord = new int[cap];
        bakedLightWord = new int[cap];
        materialId = new int[cap];
        emissive = new boolean[cap];
        cardinalHint = new QuadDirection[cap];
        uvOriginU = new float[cap];
        uvOriginV = new float[cap];
        uvAxisUU = new float[cap];
        uvAxisUV = new float[cap];
        uvAxisVU = new float[cap];
        uvAxisVV = new float[cap];
    }

    public void clear() {
        size = 0;
    }

    public int size() {
        return size;
    }

    public boolean isEmpty() {
        return size == 0;
    }

    public QuadDirection cardinalHint(int i) {
        return cardinalHint[i];
    }

    public int renderLayer(int i) {
        return renderLayer[i];
    }

    public boolean emissive(int i) {
        return emissive[i];
    }

    public int packedColor(int i) {
        return packedColor[i];
    }

    public int cutoutMaskId(int i) {
        return cutoutMaskId[i];
    }

    public int bakedShadeWord(int i) {
        return bakedShadeWord[i];
    }

    public int bakedLightWord(int i) {
        return bakedLightWord[i];
    }

    public int materialId(int i) {
        return materialId[i];
    }

    public int alphaCutoffMode(int i) {
        return alphaCutoffMode[i];
    }

    public float uvOriginU(int i) {
        return uvOriginU[i];
    }

    public float uvOriginV(int i) {
        return uvOriginV[i];
    }

    public float uvAxisUU(int i) {
        return uvAxisUU[i];
    }

    public float uvAxisUV(int i) {
        return uvAxisUV[i];
    }

    public float uvAxisVU(int i) {
        return uvAxisVU[i];
    }

    public float uvAxisVV(int i) {
        return uvAxisVV[i];
    }

    public float p0x(int i) {
        return p0x[i];
    }

    public float p0y(int i) {
        return p0y[i];
    }

    public float p0z(int i) {
        return p0z[i];
    }

    public float p1x(int i) {
        return p1x[i];
    }

    public float p1y(int i) {
        return p1y[i];
    }

    public float p1z(int i) {
        return p1z[i];
    }

    public float p3x(int i) {
        return p3x[i];
    }

    public float p3y(int i) {
        return p3y[i];
    }

    public float p3z(int i) {
        return p3z[i];
    }

    /**
     * Appends one Stream 1 input quad deriving default alpha-cutoff mode matching MC 26.3
     * CUTOUT_TERRAIN (0.5).
     */
    public void add(
            float p0x,
            float p0y,
            float p0z,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            int renderLayer,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOriginU,
            float uvOriginV,
            float uvAxisUU,
            float uvAxisUV,
            float uvAxisVU,
            float uvAxisVV,
            int bakedShadeWord,
            int bakedLightWord,
            int materialId) {
        int cutoff =
                renderLayer == GeneralQuadLayout.LAYER_CUTOUT
                        ? GeneralQuadLayout.ALPHA_CUTOFF_0_5
                        : GeneralQuadLayout.ALPHA_CUTOFF_NONE;
        addWithCutoff(
                p0x,
                p0y,
                p0z,
                p1x,
                p1y,
                p1z,
                p3x,
                p3y,
                p3z,
                renderLayer,
                cutoff,
                emissive,
                cardinalHint,
                packedColor,
                cutoutMaskId,
                uvOriginU,
                uvOriginV,
                uvAxisUU,
                uvAxisUV,
                uvAxisVU,
                uvAxisVV,
                bakedShadeWord,
                bakedLightWord,
                materialId);
    }

    /** Appends one Stream 1 input quad with explicit alpha-cutoff mode. */
    public void addWithCutoff(
            float p0x,
            float p0y,
            float p0z,
            float p1x,
            float p1y,
            float p1z,
            float p3x,
            float p3y,
            float p3z,
            int renderLayer,
            int cutoffMode,
            boolean emissive,
            QuadDirection cardinalHint,
            int packedColor,
            int cutoutMaskId,
            float uvOriginU,
            float uvOriginV,
            float uvAxisUU,
            float uvAxisUV,
            float uvAxisVU,
            float uvAxisVV,
            int bakedShadeWord,
            int bakedLightWord,
            int materialId) {
        if (size >= this.p0x.length) {
            grow(this.p0x.length * 2);
        }
        int i = size++;
        this.p0x[i] = p0x;
        this.p0y[i] = p0y;
        this.p0z[i] = p0z;
        this.p1x[i] = p1x;
        this.p1y[i] = p1y;
        this.p1z[i] = p1z;
        this.p3x[i] = p3x;
        this.p3y[i] = p3y;
        this.p3z[i] = p3z;
        this.renderLayer[i] = renderLayer;
        this.alphaCutoffMode[i] = cutoffMode;
        this.emissive[i] = emissive;
        this.cardinalHint[i] = cardinalHint;
        this.packedColor[i] = packedColor;
        this.cutoutMaskId[i] = cutoutMaskId;
        this.uvOriginU[i] = uvOriginU;
        this.uvOriginV[i] = uvOriginV;
        this.uvAxisUU[i] = uvAxisUU;
        this.uvAxisUV[i] = uvAxisUV;
        this.uvAxisVU[i] = uvAxisVU;
        this.uvAxisVV[i] = uvAxisVV;
        this.bakedShadeWord[i] = bakedShadeWord;
        this.bakedLightWord[i] = bakedLightWord;
        this.materialId[i] = materialId;
    }

    private void grow(int newCap) {
        p0x = Arrays.copyOf(p0x, newCap);
        p0y = Arrays.copyOf(p0y, newCap);
        p0z = Arrays.copyOf(p0z, newCap);
        p1x = Arrays.copyOf(p1x, newCap);
        p1y = Arrays.copyOf(p1y, newCap);
        p1z = Arrays.copyOf(p1z, newCap);
        p3x = Arrays.copyOf(p3x, newCap);
        p3y = Arrays.copyOf(p3y, newCap);
        p3z = Arrays.copyOf(p3z, newCap);
        renderLayer = Arrays.copyOf(renderLayer, newCap);
        alphaCutoffMode = Arrays.copyOf(alphaCutoffMode, newCap);
        packedColor = Arrays.copyOf(packedColor, newCap);
        cutoutMaskId = Arrays.copyOf(cutoutMaskId, newCap);
        bakedShadeWord = Arrays.copyOf(bakedShadeWord, newCap);
        bakedLightWord = Arrays.copyOf(bakedLightWord, newCap);
        materialId = Arrays.copyOf(materialId, newCap);
        emissive = Arrays.copyOf(emissive, newCap);
        cardinalHint = Arrays.copyOf(cardinalHint, newCap);
        uvOriginU = Arrays.copyOf(uvOriginU, newCap);
        uvOriginV = Arrays.copyOf(uvOriginV, newCap);
        uvAxisUU = Arrays.copyOf(uvAxisUU, newCap);
        uvAxisUV = Arrays.copyOf(uvAxisUV, newCap);
        uvAxisVU = Arrays.copyOf(uvAxisVU, newCap);
        uvAxisVV = Arrays.copyOf(uvAxisVV, newCap);
    }
}
