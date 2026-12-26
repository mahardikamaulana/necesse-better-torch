package xeraphire.lighting.patch;

import necesse.engine.modLoader.annotations.ModConstructorPatch;
import necesse.level.maps.Level;
import necesse.level.maps.light.LightManager;
import necesse.level.maps.light.SourcedLightArea;
import necesse.level.maps.light.StaticLightUpdater;
import necesse.level.maps.light.StaticLightUpdaterCompute;
import necesse.level.maps.regionSystem.RegionBoundsExecutor;
import net.bytebuddy.asm.Advice;
import xeraphire.lighting.Config;
import xeraphire.lighting.LightingMod;

import java.awt.Point;
import java.lang.reflect.Field;
import java.util.LinkedList;

/**
 * The game updates the light up to 25 tiles around a change, which is as far as its own lights reach. The lights of this
 * mod reach further. Without a larger area, any change within their light but more than 25 tiles away makes the update
 * fail and leaves the old light behind.
 */
public class StaticLightUpdaterPatch {

    // Light levels can be configured up to 5000, but an area that large would freeze the game
    private static final int MAX_REACH = 70;
    // Light loses at least this much of its level on every tile
    private static final float LEVEL_PER_TILE = 10.0f;

    private static final Field LEVEL_FIELD;

    static {
        try {
            LEVEL_FIELD = StaticLightUpdater.class.getDeclaredField("level");
            LEVEL_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static Level getLevel(StaticLightUpdater updater) {
        try {
            return (Level) LEVEL_FIELD.get(updater);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static int getReach(int lightLevel) {
        return Math.max(LightManager.lightDistance, Math.min(MAX_REACH, (int) Math.ceil(lightLevel / LEVEL_PER_TILE)));
    }

    /**
     * How far the brightest light of this mod reaches.
     */
    public static int getMaxReach() {
        Config config = LightingMod.getConfig();
        if (config == null) {
            return LightManager.lightDistance;
        }
        int lightLevel = Math.max(config.getTorchLightLevel(), config.getSteelLampLightLevel());
        lightLevel = Math.max(lightLevel, config.getWoodenLanternLightLevel());
        lightLevel = Math.max(lightLevel, config.getPhoenixLampLightLevel());
        lightLevel = Math.max(lightLevel, config.getAbyssLanternLightLevel());
        return getReach(lightLevel);
    }

    @ModConstructorPatch(target = StaticLightUpdater.class, arguments = {LightManager.class, int.class, int.class, int.class, int.class})
    public static class UpdaterInitPatch {

        @Advice.OnMethodExit
        public static void onExit(
                @Advice.FieldValue("level") Level level,
                @Advice.FieldValue("startTileX") int startTileX,
                @Advice.FieldValue("startTileY") int startTileY,
                @Advice.FieldValue("endTileX") int endTileX,
                @Advice.FieldValue("endTileY") int endTileY,
                @Advice.FieldValue(value = "regions", readOnly = false) RegionBoundsExecutor regions
        ) {
            int reach = getMaxReach();
            regions = new RegionBoundsExecutor(
                    level.regionManager,
                    level.limitTileXToBounds(startTileX - reach),
                    level.limitTileYToBounds(startTileY - reach),
                    level.limitTileXToBounds(endTileX + reach),
                    level.limitTileYToBounds(endTileY + reach),
                    false
            );
        }
    }

    @ModConstructorPatch(target = StaticLightUpdaterCompute.class, arguments = {StaticLightUpdater.class, int.class, int.class, int.class, int.class})
    public static class ComputeInitPatch {

        @Advice.OnMethodEnter
        public static void onEnter(
                @Advice.Argument(0) StaticLightUpdater updater,
                @Advice.Argument(value = 1, readOnly = false) int startTileX,
                @Advice.Argument(value = 2, readOnly = false) int startTileY,
                @Advice.Argument(value = 3, readOnly = false) int endTileX,
                @Advice.Argument(value = 4, readOnly = false) int endTileY
        ) {
            // The given area already includes the normal light distance
            int extra = getMaxReach() - LightManager.lightDistance;
            Level level = getLevel(updater);
            startTileX = level.limitTileXToBounds(startTileX - extra);
            startTileY = level.limitTileYToBounds(startTileY - extra);
            endTileX = level.limitTileXToBounds(endTileX + extra);
            endTileY = level.limitTileYToBounds(endTileY + extra);
        }

        @Advice.OnMethodExit
        public static void onExit(
                @Advice.FieldValue("area") SourcedLightArea area,
                @Advice.FieldValue(value = "open", readOnly = false) LinkedList<Point> open
        ) {
            open = new OpenTiles(area);
        }
    }

    /**
     * The tiles the light still has to spread from. The game checks if a tile is already in the list for every lit tile,
     * which is slow for lights that reach far when it has to search the whole list.
     */
    public static class OpenTiles extends LinkedList<Point> {

        private final SourcedLightArea area;
        private final boolean[] contained;

        public OpenTiles(SourcedLightArea area) {
            this.area = area;
            this.contained = new boolean[area.width * (area.endY - area.startY + 1)];
        }

        private int getIndex(Point tile) {
            return tile.x - area.startX + (tile.y - area.startY) * area.width;
        }

        @Override
        public boolean add(Point tile) {
            contained[getIndex(tile)] = true;
            return super.add(tile);
        }

        @Override
        public Point removeFirst() {
            Point tile = super.removeFirst();
            contained[getIndex(tile)] = false;
            return tile;
        }

        @Override
        public boolean contains(Object tile) {
            return contained[getIndex((Point) tile)];
        }
    }
}
