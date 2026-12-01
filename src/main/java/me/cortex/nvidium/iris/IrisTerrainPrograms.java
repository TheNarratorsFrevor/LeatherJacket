package me.cortex.nvidium.iris;

/** CONTRACT (owner: Iris glue agent D). Program set for the current Iris pipeline, cached by
 *  (SodiumTerrainPipeline identity, PipelineManager.getVersionCounterForSodiumShaderReload()). */
public class IrisTerrainPrograms {
    /** @return programs for the current pipeline, or null if Iris has no SodiumTerrainPipeline right now (transient).
     *  @throws UnsupportedPackException if the pack can't be supported (caller blacklists via IrisCompat). */
    public static IrisTerrainPrograms current() throws UnsupportedPackException { return null; }
    /** Delete all cached GL programs (world renderer teardown). */
    public static void deleteAll() {}

    public IrisTerrainProgram opaque() { throw new UnsupportedOperationException(); }
    public IrisTerrainProgram translucent() { throw new UnsupportedOperationException(); }
    /** null when the pack has no shadow pass. */
    public IrisTerrainProgram shadowOpaque() { return null; }
    /** null when the pack has no shadow pass. */
    public IrisTerrainProgram shadowTranslucent() { return null; }
}
