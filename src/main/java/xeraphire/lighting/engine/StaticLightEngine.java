package xeraphire.lighting.engine;

import necesse.level.gameObject.GameObject;
import necesse.level.maps.Level;
import necesse.level.maps.light.GameLight;
import necesse.level.maps.light.LightManager;
import necesse.level.maps.light.SourcedGameLight;
import necesse.level.maps.regionSystem.Region;
import necesse.level.maps.regionSystem.layers.lighting.LightingRegionLayer;

import java.awt.Point;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.concurrent.ExecutorService;

/**
 * Replaces how the game updates the light of torches, lamps and other light sources.
 * <p>
 * The game removes every light that reaches a changed tile and spreads all of it again, which gets slow for lights that
 * reach far. This only touches the tiles where the light really changes: it removes light that lost its way to its source,
 * fills the gap from the light around it, and writes the tiles that ended up different. The light looks the same.
 * <p>
 * The light data stays in the game's own format: every tile has a list with the brightest light of each color that reaches
 * it, plus the light of a source on the tile itself.
 */
public final class StaticLightEngine {

    // Light loses at least this much of its level on every tile
    private static final int LEVEL_PER_TILE = 10;
    // Lights that reach further than this are cut off, a larger area would freeze the game
    private static final int MAX_REACH = 128;
    // Differences smaller than this are rounding errors
    private static final float EPSILON = 0.01f;
    private static final int REGION_BITS = 4;
    private static final int REGION_MASK = (1 << REGION_BITS) - 1;

    // Light spreads in circles in the new renderer version of the game, and in diamonds in the normal version
    private static final boolean ROUND = hasRoundLight();
    private static final float DIAGONAL = (float) Math.sqrt(2.0);
    private static final int RATIO_SIZE = 64;
    private static final float[] RATIOS = new float[RATIO_SIZE * RATIO_SIZE];

    // The first 4 directions are straight, the others diagonal
    private static final int[] DIRECTION_X = {0, -1, 1, 0, -1, 1, -1, 1};
    private static final int[] DIRECTION_Y = {-1, 0, 0, 1, -1, -1, 1, 1};
    private static final int DIRECTIONS = ROUND ? 8 : 4;

    private static final Field SOURCES_FIELD = getField(LightingRegionLayer.class, "staticSources");
    private static final Field EXECUTOR_FIELD = getField(LightManager.class, "updateExecutor");

    private static final ThreadLocal<StaticLightEngine> ENGINES = ThreadLocal.withInitial(StaticLightEngine::new);

    static {
        for (int x = 0; x < RATIO_SIZE; x++) {
            for (int y = 0; y < RATIO_SIZE; y++) {
                RATIOS[x + y * RATIO_SIZE] = computeRatio(x, y);
            }
        }
    }

    /**
     * A light source in the color that is being updated.
     */
    private static final class Source {
        final int x;
        final int y;
        final float level;
        final GameLight color;
        final Source next;
        // Most tiles at the same distance have the same level, so they can share their light
        final SourcedGameLight[] shared;
        // There is no light on the tile of the source anymore
        final boolean gone;

        Source(int x, int y, float level, boolean gone, GameLight color, Source next) {
            this.x = x;
            this.y = y;
            this.level = level;
            this.gone = gone;
            this.color = color;
            this.next = next;
            this.shared = ROUND ? null : new SourcedGameLight[(int) (level / LEVEL_PER_TILE) + 1];
        }

        SourcedGameLight createLight(float level) {
            if (shared == null) {
                return newLight(level);
            }
            int steps = (int) ((this.level - level) / LEVEL_PER_TILE);
            if (steps < 0 || steps >= shared.length || this.level - steps * LEVEL_PER_TILE != level) {
                return newLight(level);
            }
            SourcedGameLight light = shared[steps];
            if (light == null) {
                shared[steps] = light = newLight(level);
            }
            return light;
        }

        private SourcedGameLight newLight(float level) {
            GameLight light = color.copy();
            light.setLevel(level);
            return new SpreadLight(x, y, light, this.level);
        }
    }

    /**
     * Light on a tile that remembers the level at its source. The source can be in a part of the level that is not loaded.
     */
    private static final class SpreadLight extends SourcedGameLight {
        final float sourceLevel;

        SpreadLight(int sourceX, int sourceY, GameLight light, float sourceLevel) {
            super(sourceX, sourceY, light);
            this.sourceLevel = sourceLevel;
        }
    }

    private Level level;

    // The area that can change. All tile arrays use the index in this area
    private int startX;
    private int startY;
    private int width;
    private int height;
    // Rows of the tile arrays have a power of two as length, so no division is needed to get the position of an index
    private int rowBits;
    private int regionStartX;
    private int regionStartY;
    private int regionWidth;
    private Region[] regions = new Region[0];
    private LinkedList<SourcedGameLight>[][][] regionSources = newRegionSources(0);

    // Values are only valid if their stamp has the current number, so the arrays never have to be cleared
    private int updateStamp;
    private int colorStamp;
    private int[] modifierStamps = new int[0];
    private int[] modifiers;
    private int[] changedStamps;
    private GameLight[] changedLights;
    private int[] dirtyStamps;
    private int[] loadedStamps;
    private float[] levels;
    // The level without the correction for round light. Same as the level if light is not round
    private float[] pathLevels;
    private Source[] sources;
    private int[] touchedStamps;

    private final TileQueue open = new TileQueue();
    private final TileQueue checks = new TileQueue();
    private int[] touched;
    private int touchedCount;
    private int[] dirty;
    private int dirtyCount;
    private int[] vacated;
    private int vacatedCount;

    private int[] changedX = new int[16];
    private int[] changedY = new int[16];
    private GameLight[] newLights = new GameLight[16];
    private int changedCount;

    private int[] colors = new int[8];
    private int colorCount;
    private int color;
    private final Source[] sourceTable = new Source[64];
    private Source lastSource;

    private StaticLightEngine() {
    }

    /**
     * Updates the light after the given tiles changed.
     */
    public static void update(LightManager manager, Iterable<Point> tiles, boolean concurrently) {
        if (!manager.level.isLoadingComplete()) {
            return;
        }
        ExecutorService executor;
        try {
            executor = (ExecutorService) EXECUTOR_FIELD.get(manager);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        if (executor == null) {
            return;
        }
        if (concurrently) {
            executor.execute(() -> {
                try {
                    ENGINES.get().run(manager, tiles);
                } catch (Exception e) {
                    System.err.println("Error updating light");
                    e.printStackTrace();
                }
            });
        } else {
            ENGINES.get().run(manager, tiles);
        }
    }

    private void run(LightManager manager, Iterable<Point> tiles) {
        synchronized (manager.sourcesLock) {
            level = manager.level;
            try {
                float maxLevel = findChanges(tiles);
                if (maxLevel <= 0) {
                    return;
                }
                int reach = Math.min(MAX_REACH, (int) Math.ceil(maxLevel / LEVEL_PER_TILE)) + 1;
                setArea(startX - reach, startY - reach, startX + width - 1 + reach, startY + height - 1 + reach);
                prepareArrays();
                for (int i = 0; i < changedCount; i++) {
                    int index = getIndex(changedX[i], changedY[i]);
                    changedStamps[index] = updateStamp;
                    changedLights[index] = newLights[i];
                }
                for (int i = 0; i < colorCount; i++) {
                    updateColor(colors[i]);
                }
                synchronized (manager.lightsLock) {
                    for (int i = 0; i < dirtyCount; i++) {
                        updateTileLight(manager, dirty[i]);
                    }
                }
            } finally {
                level = null;
                Arrays.fill(regions, null);
                Arrays.fill(regionSources, null);
                Arrays.fill(sourceTable, null);
                lastSource = null;
            }
        }
    }

    /**
     * Collects the changed tiles and the colors around them.
     *
     * @return The highest light level at the changes
     */
    private float findChanges(Iterable<Point> tiles) {
        int minX = Integer.MAX_VALUE;
        int minY = Integer.MAX_VALUE;
        int maxX = Integer.MIN_VALUE;
        int maxY = Integer.MIN_VALUE;
        changedCount = 0;
        colorCount = 0;
        for (Point tile : tiles) {
            if (changedCount == changedX.length) {
                changedX = Arrays.copyOf(changedX, changedCount * 2);
                changedY = Arrays.copyOf(changedY, changedCount * 2);
                newLights = Arrays.copyOf(newLights, changedCount * 2);
            }
            changedX[changedCount] = tile.x;
            changedY[changedCount++] = tile.y;
            minX = Math.min(minX, tile.x);
            minY = Math.min(minY, tile.y);
            maxX = Math.max(maxX, tile.x);
            maxY = Math.max(maxY, tile.y);
        }
        if (changedCount == 0) {
            return 0;
        }

        float maxLevel = 0;
        setArea(minX - 1, minY - 1, maxX + 1, maxY + 1);
        int loadedCount = 0;
        for (int i = 0; i < changedCount; i++) {
            int x = changedX[i];
            int y = changedY[i];
            Region region = isInside(x, y) ? getRegion(x, y) : null;
            if (region == null) {
                continue;
            }
            GameLight light = getNewLight(region, x, y);
            if (light.getLevel() > 0) {
                maxLevel = Math.max(maxLevel, light.getLevel());
                addColor(light.getColorHash());
            } else {
                light = null;
            }
            changedX[loadedCount] = x;
            changedY[loadedCount] = y;
            newLights[loadedCount++] = light;
        }
        changedCount = loadedCount;
        for (int y = startY; y < startY + height; y++) {
            for (int x = startX; x < startX + width; x++) {
                LinkedList<SourcedGameLight> lights = getSources(x, y);
                if (lights == null) {
                    continue;
                }
                for (SourcedGameLight light : lights) {
                    maxLevel = Math.max(maxLevel, light.light.getLevel());
                    addColor(light.light.getColorHash());
                }
            }
        }
        return maxLevel;
    }

    /**
     * The light of the objects and the floor on the tile itself.
     */
    private GameLight getNewLight(Region region, int x, int y) {
        GameLight light = region.objectLayer.getCombinedLightByRegion(x & REGION_MASK, y & REGION_MASK);
        light.combine(region.tileLayer.getTileByRegion(x & REGION_MASK, y & REGION_MASK).getLight(level));
        return light;
    }

    private void addColor(int color) {
        for (int i = 0; i < colorCount; i++) {
            if (colors[i] == color) {
                return;
            }
        }
        if (colorCount == colors.length) {
            colors = Arrays.copyOf(colors, colorCount * 2);
        }
        colors[colorCount++] = color;
    }

    private void setArea(int startX, int startY, int endX, int endY) {
        this.startX = level.limitTileXToBounds(startX);
        this.startY = level.limitTileYToBounds(startY);
        width = level.limitTileXToBounds(endX) - this.startX + 1;
        height = level.limitTileYToBounds(endY) - this.startY + 1;
        rowBits = 32 - Integer.numberOfLeadingZeros(width - 1);
        regionStartX = this.startX >> REGION_BITS;
        regionStartY = this.startY >> REGION_BITS;
        regionWidth = (this.startX + width - 1 >> REGION_BITS) - regionStartX + 1;
        int regionHeight = (this.startY + height - 1 >> REGION_BITS) - regionStartY + 1;
        int count = regionWidth * regionHeight;
        if (regions.length < count) {
            regions = new Region[count];
            regionSources = newRegionSources(count);
        }
        for (int i = 0; i < count; i++) {
            Region region = level.regionManager.getRegion(regionStartX + i % regionWidth, regionStartY + i / regionWidth, false);
            regions[i] = region;
            regionSources[i] = region == null ? null : getSources(region);
        }
    }

    private void prepareArrays() {
        int size = height << rowBits;
        if (modifierStamps.length < size) {
            modifierStamps = new int[size];
            modifiers = new int[size];
            changedStamps = new int[size];
            changedLights = new GameLight[size];
            dirtyStamps = new int[size];
            loadedStamps = new int[size];
            levels = new float[size];
            pathLevels = new float[size];
            sources = new Source[size];
            touchedStamps = new int[size];
            touched = new int[size];
            dirty = new int[size];
            vacated = new int[size];
            open.setSize(size);
            checks.setSize(size);
        }
        open.clear();
        checks.clear();
        updateStamp++;
        dirtyCount = 0;
    }

    private void updateColor(int color) {
        this.color = color;
        colorStamp++;
        touchedCount = 0;
        vacatedCount = 0;
        Arrays.fill(sourceTable, null);
        lastSource = null;

        for (int i = 0; i < changedCount; i++) {
            int x = changedX[i];
            int y = changedY[i];
            SourcedGameLight oldLight = findOwnLight(getSources(x, y), x, y);
            float oldLevel = oldLight == null ? 0 : oldLight.light.getLevel();
            float newLevel = newLights[i] != null && newLights[i].getColorHash() == color ? newLights[i].getLevel() : 0;
            if (oldLevel != newLevel) {
                touch(getIndex(x, y));
                if (oldLevel > 0) {
                    removeSource(x, y, (int) Math.ceil(oldLevel / LEVEL_PER_TILE));
                }
            }
        }

        // Light can only have lost its way to its source next to a change
        for (int i = 0; i < changedCount; i++) {
            addNeighbours(checks, changedX[i], changedY[i]);
        }
        while (!checks.isEmpty()) {
            int index = checks.remove();
            Source source = sources[index];
            if (source == null || isSupported(index, source)) {
                continue;
            }
            if (source.gone) {
                // Its light can be split in parts by other lights, so it is not enough to follow it from here
                removeSource(source.x, source.y, Integer.MAX_VALUE / 4);
                continue;
            }
            float pathLevel = pathLevels[index];
            vacate(index);
            int x = getX(index);
            int y = getY(index);
            for (int direction = 0; direction < DIRECTIONS; direction++) {
                int nextX = x + DIRECTION_X[direction];
                int nextY = y + DIRECTION_Y[direction];
                if (!isInside(nextX, nextY)) {
                    continue;
                }
                int next = getIndex(nextX, nextY);
                load(next);
                if (sources[next] == source && pathLevels[next] < pathLevel) {
                    checks.add(next, colorStamp);
                }
            }
        }

        for (int i = 0; i < changedCount; i++) {
            addLit(open, getIndex(changedX[i], changedY[i]));
            addNeighbours(open, changedX[i], changedY[i]);
        }
        for (int i = 0; i < vacatedCount; i++) {
            addLit(open, vacated[i]);
            addNeighbours(open, getX(vacated[i]), getY(vacated[i]));
        }
        while (!open.isEmpty()) {
            spread(open.remove());
        }

        for (int i = 0; i < touchedCount; i++) {
            applyTile(touched[i]);
        }
    }

    /**
     * Removes all light of the source on the given tile, except on the tile itself.
     */
    private void removeSource(int sourceX, int sourceY, int reach) {
        int minY = Math.max(startY, sourceY - reach);
        int maxY = Math.min(startY + height - 1, sourceY + reach);
        for (int y = minY; y <= maxY; y++) {
            int rowReach = ROUND ? reach : reach - Math.abs(y - sourceY);
            int minX = Math.max(startX, sourceX - rowReach);
            int maxX = Math.min(startX + width - 1, sourceX + rowReach);
            for (int x = minX; x <= maxX; x++) {
                if (x == sourceX && y == sourceY) {
                    continue;
                }
                int index = getIndex(x, y);
                load(index);
                Source source = sources[index];
                if (source != null && source.x == sourceX && source.y == sourceY) {
                    vacate(index);
                }
            }
        }
    }

    private void addNeighbours(TileQueue queue, int x, int y) {
        for (int direction = 0; direction < DIRECTIONS; direction++) {
            int nextX = x + DIRECTION_X[direction];
            int nextY = y + DIRECTION_Y[direction];
            if (isInside(nextX, nextY)) {
                addLit(queue, getIndex(nextX, nextY));
            }
        }
    }

    private void addLit(TileQueue queue, int index) {
        load(index);
        if (sources[index] != null) {
            queue.add(index, colorStamp);
        }
    }

    /**
     * If the light on the tile still comes from a neighbour that is closer to the source.
     */
    private boolean isSupported(int index, Source source) {
        int x = getX(index);
        int y = getY(index);
        if (source.x == x && source.y == y) {
            return true;
        }
        if (source.gone) {
            return false;
        }
        for (int direction = 0; direction < DIRECTIONS; direction++) {
            int fromX = x + DIRECTION_X[direction];
            int fromY = y + DIRECTION_Y[direction];
            if (!isInside(fromX, fromY)) {
                if (isInsideLevel(fromX, fromY)) {
                    return true;
                }
                continue;
            }
            if (getRegion(fromX, fromY) == null) {
                // It could come from there, that part of the level is not loaded
                return true;
            }
            int from = getIndex(fromX, fromY);
            load(from);
            float pathLevel;
            if (sources[from] == source) {
                pathLevel = pathLevels[from];
            } else if (source.x == fromX && source.y == fromY) {
                pathLevel = source.level;
            } else {
                continue;
            }
            int modifier = getModifier(from);
            if (direction < 4) {
                pathLevel -= modifier;
            } else if (canSpreadDiagonally(modifier, fromX, fromY, x, y)) {
                pathLevel -= modifier * DIAGONAL;
            } else {
                continue;
            }
            if (getLevel(source, x, y, pathLevel) >= levels[index] - EPSILON) {
                return true;
            }
        }
        return false;
    }

    private void spread(int index) {
        Source source = sources[index];
        if (source == null) {
            return;
        }
        int x = getX(index);
        int y = getY(index);
        float pathLevel = pathLevels[index];
        // Round light can still have a level where its path level already ran out
        if (!ROUND && pathLevel <= LEVEL_PER_TILE) {
            return;
        }
        int modifier = getModifier(index);
        for (int direction = 0; direction < 4; direction++) {
            spreadTo(source, x + DIRECTION_X[direction], y + DIRECTION_Y[direction], pathLevel - modifier);
        }
        for (int direction = 4; direction < DIRECTIONS; direction++) {
            int nextX = x + DIRECTION_X[direction];
            int nextY = y + DIRECTION_Y[direction];
            if (isInside(nextX, nextY) && canSpreadDiagonally(modifier, x, y, nextX, nextY)) {
                spreadTo(source, nextX, nextY, pathLevel - modifier * DIAGONAL);
            }
        }
    }

    private void spreadTo(Source source, int x, int y, float pathLevel) {
        if (!isInside(x, y)) {
            return;
        }
        float level = getLevel(source, x, y, pathLevel);
        if (level <= EPSILON) {
            return;
        }
        int index = getIndex(x, y);
        load(index);
        if (level <= levels[index] + EPSILON || getRegion(x, y) == null) {
            return;
        }
        levels[index] = level;
        pathLevels[index] = pathLevel;
        sources[index] = source;
        touch(index);
        open.add(index, colorStamp);
    }

    private boolean canSpreadDiagonally(int modifier, int fromX, int fromY, int toX, int toY) {
        return getModifier(getIndex(fromX, toY)) <= modifier && getModifier(getIndex(toX, fromY)) <= modifier;
    }

    /**
     * Reads the brightest light in the current color.
     */
    private void load(int index) {
        if (loadedStamps[index] == colorStamp) {
            return;
        }
        loadedStamps[index] = colorStamp;
        levels[index] = 0;
        pathLevels[index] = 0;
        sources[index] = null;
        int x = getX(index);
        int y = getY(index);
        boolean changed = changedStamps[index] == updateStamp;
        LinkedList<SourcedGameLight> lights = getSources(x, y);
        if (lights != null) {
            SourcedGameLight best = null;
            for (SourcedGameLight light : lights) {
                if (light.light.getColorHash() != color || changed && isOwnLight(light, x, y)) {
                    continue;
                }
                if (best == null || light.light.getLevel() > best.light.getLevel()) {
                    best = light;
                }
            }
            if (best != null) {
                setLight(index, x, y, best);
            }
        }
        if (changed) {
            loadChangedLight(index, x, y);
        }
    }

    private void loadChangedLight(int index, int x, int y) {
        GameLight light = changedLights[index];
        if (light != null && light.getColorHash() == color && light.getLevel() >= levels[index]) {
            levels[index] = light.getLevel();
            pathLevels[index] = light.getLevel();
            sources[index] = getSource(x, y, light, light.getLevel());
        }
    }

    private void setLight(int index, int x, int y, SourcedGameLight light) {
        float level = light.light.getLevel();
        float sourceLevel = light instanceof SpreadLight ? ((SpreadLight) light).sourceLevel : level;
        Source source = getSource(light.sourceTileX, light.sourceTileY, light.light, sourceLevel);
        levels[index] = level;
        pathLevels[index] = getPathLevel(source, x, y, level);
        sources[index] = source;
    }

    /**
     * Removes the light on the tile. Only the light of a source on the tile itself stays.
     */
    private void vacate(int index) {
        levels[index] = 0;
        pathLevels[index] = 0;
        sources[index] = null;
        touch(index);
        vacated[vacatedCount++] = index;
        int x = getX(index);
        int y = getY(index);
        if (changedStamps[index] == updateStamp) {
            loadChangedLight(index, x, y);
        } else {
            SourcedGameLight light = findOwnLight(getSources(x, y), x, y);
            if (light != null) {
                setLight(index, x, y, light);
            }
        }
    }

    private void touch(int index) {
        if (touchedStamps[index] != colorStamp) {
            touchedStamps[index] = colorStamp;
            load(index);
            touched[touchedCount++] = index;
        }
    }

    /**
     * Writes the light in the current color back to the level.
     */
    private void applyTile(int index) {
        int x = getX(index);
        int y = getY(index);
        LinkedList<SourcedGameLight>[][] regionSources = this.regionSources[getRegionIndex(x, y)];
        if (regionSources == null) {
            return;
        }
        LinkedList<SourcedGameLight> lights = regionSources[x & REGION_MASK][y & REGION_MASK];
        Source source = sources[index];
        float level = levels[index];
        boolean changedTile = changedStamps[index] == updateStamp;
        GameLight ownLight = changedTile ? changedLights[index] : null;
        if (ownLight != null && ownLight.getColorHash() != color) {
            ownLight = null;
        }
        if (source != null && source.x == x && source.y == y) {
            source = null;
        }

        boolean changed = false;
        if (lights != null) {
            Iterator<SourcedGameLight> iterator = lights.iterator();
            while (iterator.hasNext()) {
                SourcedGameLight light = iterator.next();
                if (light.light.getColorHash() != color) {
                    continue;
                }
                if (isOwnLight(light, x, y)) {
                    if (!changedTile) {
                        continue;
                    }
                    if (ownLight != null && ownLight.getLevel() == light.light.getLevel()) {
                        ownLight = null;
                        continue;
                    }
                } else if (source != null && source.x == light.sourceTileX && source.y == light.sourceTileY && Math.abs(level - light.light.getLevel()) <= EPSILON) {
                    source = null;
                    continue;
                }
                iterator.remove();
                changed = true;
            }
        }
        if (source != null || ownLight != null) {
            if (lights == null) {
                lights = new LinkedList<>();
                regionSources[x & REGION_MASK][y & REGION_MASK] = lights;
            }
            if (source != null) {
                lights.add(source.createLight(level));
            }
            if (ownLight != null) {
                lights.add(new SourcedGameLight(x, y, ownLight));
            }
            changed = true;
        }
        if (changed && dirtyStamps[index] != updateStamp) {
            dirtyStamps[index] = updateStamp;
            dirty[dirtyCount++] = index;
        }
    }

    /**
     * Mixes all colors on the tile to the light that is shown.
     */
    private void updateTileLight(LightManager manager, int index) {
        int x = getX(index);
        int y = getY(index);
        LinkedList<SourcedGameLight>[][] regionSources = this.regionSources[getRegionIndex(x, y)];
        LinkedList<SourcedGameLight> lights = regionSources[x & REGION_MASK][y & REGION_MASK];
        GameLight result;
        if (lights == null || lights.isEmpty()) {
            regionSources[x & REGION_MASK][y & REGION_MASK] = null;
            result = manager.newLight(0.0f);
        } else if (lights.size() == 1) {
            result = lights.getFirst().light.copy();
        } else {
            SourcedGameLight[] sorted = lights.toArray(new SourcedGameLight[0]);
            Arrays.sort(sorted, StaticLightEngine::compareLights);
            result = sorted[0].light.copy();
            for (int i = 1; i < sorted.length; i++) {
                result.combine(sorted[i].light);
            }
        }
        getRegion(x, y).lightLayer.setStaticLightByRegion(x & REGION_MASK, y & REGION_MASK, result);
    }

    private static int compareLights(SourcedGameLight first, SourcedGameLight second) {
        int result = Float.compare(first.light.getLevel(), second.light.getLevel());
        if (result == 0) {
            result = Integer.compare(first.sourceTileX, second.sourceTileX);
        }
        return result == 0 ? Integer.compare(first.sourceTileY, second.sourceTileY) : result;
    }

    private Source getSource(int sourceX, int sourceY, GameLight light, float sourceLevel) {
        Source source = lastSource;
        if (source != null && source.x == sourceX && source.y == sourceY) {
            return source;
        }
        int slot = sourceX * 31 + sourceY & sourceTable.length - 1;
        for (source = sourceTable[slot]; source != null; source = source.next) {
            if (source.x == sourceX && source.y == sourceY) {
                return lastSource = source;
            }
        }
        source = new Source(sourceX, sourceY, sourceLevel, isGone(sourceX, sourceY), light, sourceTable[slot]);
        sourceTable[slot] = source;
        return lastSource = source;
    }

    /**
     * If there is no light on the tile of the source anymore. This happens when a part of the level is loaded again and the
     * source in it is destroyed before its light is updated for the first time.
     */
    private boolean isGone(int sourceX, int sourceY) {
        Region region = level.regionManager.getRegion(sourceX >> REGION_BITS, sourceY >> REGION_BITS, false);
        if (region == null || findOwnLight(region.lightLayer.getStaticSourcesByRegion(sourceX & REGION_MASK, sourceY & REGION_MASK), sourceX, sourceY) != null) {
            return false;
        }
        GameLight newLight = getNewLight(region, sourceX, sourceY);
        return newLight.getLevel() <= 0 || newLight.getColorHash() != color;
    }

    private SourcedGameLight findOwnLight(LinkedList<SourcedGameLight> lights, int x, int y) {
        if (lights != null) {
            for (SourcedGameLight light : lights) {
                if (isOwnLight(light, x, y) && light.light.getColorHash() == color) {
                    return light;
                }
            }
        }
        return null;
    }

    private static boolean isOwnLight(SourcedGameLight light, int x, int y) {
        return light.sourceTileX == x && light.sourceTileY == y;
    }

    private static float getLevel(Source source, int x, int y, float pathLevel) {
        if (!ROUND) {
            return pathLevel;
        }
        return source.level - (source.level - pathLevel) * getRatio(x - source.x, y - source.y);
    }

    private static float getPathLevel(Source source, int x, int y, float level) {
        if (!ROUND) {
            return level;
        }
        return source.level - (source.level - level) / getRatio(x - source.x, y - source.y);
    }

    /**
     * The real distance compared to the distance in straight and diagonal steps.
     */
    private static float getRatio(int deltaX, int deltaY) {
        deltaX = Math.abs(deltaX);
        deltaY = Math.abs(deltaY);
        if (deltaX < RATIO_SIZE && deltaY < RATIO_SIZE) {
            return RATIOS[deltaX + deltaY * RATIO_SIZE];
        }
        return computeRatio(deltaX, deltaY);
    }

    private static float computeRatio(int deltaX, int deltaY) {
        int max = Math.max(deltaX, deltaY);
        if (max == 0) {
            return 1.0f;
        }
        float steps = max + (DIAGONAL - 1.0f) * Math.min(deltaX, deltaY);
        return (float) Math.sqrt(deltaX * deltaX + deltaY * deltaY) / steps;
    }

    /**
     * How much of its level light loses when it leaves the tile.
     */
    private int getModifier(int index) {
        if (modifierStamps[index] == updateStamp) {
            return modifiers[index];
        }
        int x = getX(index);
        int y = getY(index);
        int modifier = LEVEL_PER_TILE;
        Region region = getRegion(x, y);
        if (region != null) {
            GameObject object = region.objectLayer.getObjectByRegion(0, x & REGION_MASK, y & REGION_MASK);
            if (object.getID() != 0) {
                modifier = Math.max(modifier, object.getLightLevelMod(level, x, y));
            }
        }
        modifierStamps[index] = updateStamp;
        modifiers[index] = modifier;
        return modifier;
    }

    private boolean isInside(int x, int y) {
        return x >= startX && y >= startY && x < startX + width && y < startY + height;
    }

    private boolean isInsideLevel(int x, int y) {
        return level.limitTileXToBounds(x) == x && level.limitTileYToBounds(y) == y;
    }

    private int getIndex(int x, int y) {
        return x - startX + (y - startY << rowBits);
    }

    private int getX(int index) {
        return startX + (index & (1 << rowBits) - 1);
    }

    private int getY(int index) {
        return startY + (index >> rowBits);
    }

    private int getRegionIndex(int x, int y) {
        return (x >> REGION_BITS) - regionStartX + ((y >> REGION_BITS) - regionStartY) * regionWidth;
    }

    private Region getRegion(int x, int y) {
        return regions[getRegionIndex(x, y)];
    }

    private LinkedList<SourcedGameLight> getSources(int x, int y) {
        LinkedList<SourcedGameLight>[][] sources = regionSources[getRegionIndex(x, y)];
        return sources == null ? null : sources[x & REGION_MASK][y & REGION_MASK];
    }

    @SuppressWarnings("unchecked")
    private static LinkedList<SourcedGameLight>[][] getSources(Region region) {
        try {
            return (LinkedList<SourcedGameLight>[][]) SOURCES_FIELD.get(region.lightLayer);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static LinkedList<SourcedGameLight>[][][] newRegionSources(int size) {
        return new LinkedList[size][][];
    }

    private static boolean hasRoundLight() {
        try {
            Class.forName("necesse.level.maps.light.RoundLightSpread", false, LightManager.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException e) {
            return false;
        }
    }

    private static Field getField(Class<?> owner, String name) {
        try {
            Field field = owner.getDeclaredField(name);
            field.setAccessible(true);
            return field;
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /**
     * A queue that holds every tile at most once.
     */
    private static final class TileQueue {
        private int[] tiles;
        private int[] stamps;
        private int first;
        private int count;

        void setSize(int size) {
            tiles = new int[size];
            stamps = new int[size];
        }

        void clear() {
            first = 0;
            count = 0;
        }

        boolean isEmpty() {
            return count == 0;
        }

        void add(int tile, int stamp) {
            if (stamps[tile] == stamp) {
                return;
            }
            stamps[tile] = stamp;
            int last = first + count++;
            tiles[last < tiles.length ? last : last - tiles.length] = tile;
        }

        int remove() {
            int tile = tiles[first];
            first = first + 1 == tiles.length ? 0 : first + 1;
            count--;
            stamps[tile] = 0;
            return tile;
        }
    }
}
