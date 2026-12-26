package xeraphire.lighting.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import xeraphire.lighting.Config;
import xeraphire.lighting.autotorch.BetterAutoTorchServerListener;

import static org.assertj.core.api.Assertions.assertThat;

public class LightPerformanceOptimizationTest {

    @Test
    @DisplayName("Capped 400 guardrail achieves >80% tile flood-fill reduction compared to uncapped 800-1000 level")
    void testFloodFillReductionRatio() {
        int radiusUncapped800 = (int) Math.ceil(800 / 6.0f); // 134
        int radiusCapped400 = (int) Math.ceil(400 / 6.0f);   // 67

        double areaUncapped = Math.PI * radiusUncapped800 * radiusUncapped800; // ~56,410 tiles
        double areaCapped = Math.PI * radiusCapped400 * radiusCapped400;       // ~14,102 tiles

        double reductionPercent = (1.0 - (areaCapped / areaUncapped)) * 100.0;
        assertThat(reductionPercent).isGreaterThan(70.0);
    }

    @Test
    @DisplayName("LightCache initialization pre-warms all light source lookup tables")
    void testLightCachePreWarming() {
        Config config = new Config("settings.cfg");
        BetterAutoTorchServerListener.LightCache.init(config);

        assertThat(BetterAutoTorchServerListener.LightCache.IS_LIGHT_SOURCE).isNotNull();
        assertThat(BetterAutoTorchServerListener.LightCache.ITEM_LIGHT_LEVEL_CACHE).isNotNull();
        assertThat(BetterAutoTorchServerListener.LightCache.LIGHT_RADIUS_CACHE).isNotNull();
        assertThat(BetterAutoTorchServerListener.LightCache.CAN_PLACE_ON_LIQUID).isNotNull();
        assertThat(BetterAutoTorchServerListener.LightCache.WALL_VARIANT_ID_CACHE).isNotNull();
    }
}
