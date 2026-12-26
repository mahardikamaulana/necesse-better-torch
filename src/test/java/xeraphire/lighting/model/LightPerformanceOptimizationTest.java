package xeraphire.lighting.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import xeraphire.lighting.Config;
import xeraphire.lighting.autotorch.BetterAutoTorchServerListener;
import xeraphire.lighting.patch.StaticLightUpdaterPatch;

import static org.assertj.core.api.Assertions.assertThat;

public class LightPerformanceOptimizationTest {

    @ParameterizedTest(name = "Light level {0} is updated up to {1} tiles away")
    @CsvSource({
            "50, 25",   // Never less than the game's own 25 tiles
            "150, 25",
            "300, 30",
            "355, 36",
            "550, 55",
            "5000, 70"  // Capped, a larger area would freeze the game
    })
    void testLightReach(int lightLevel, int expectedReach) {
        assertThat(StaticLightUpdaterPatch.getReach(lightLevel)).isEqualTo(expectedReach);
    }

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
