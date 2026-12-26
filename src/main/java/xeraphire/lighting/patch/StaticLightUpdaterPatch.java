package xeraphire.lighting.patch;

import necesse.engine.modLoader.annotations.ModMethodPatch;
import necesse.level.maps.light.LightManager;
import necesse.level.maps.light.StaticLightUpdater;
import net.bytebuddy.asm.Advice;
import xeraphire.lighting.engine.StaticLightEngine;

import java.awt.Point;

@ModMethodPatch(target = StaticLightUpdater.class, name = "runUpdate", arguments = {Iterable.class, boolean.class})
public class StaticLightUpdaterPatch {

    @Advice.OnMethodEnter(skipOn = Advice.OnNonDefaultValue.class)
    public static boolean onEnter(
            @Advice.FieldValue("manager") LightManager manager,
            @Advice.Argument(0) Iterable<Point> tiles,
            @Advice.Argument(1) boolean concurrently
    ) {
        StaticLightEngine.update(manager, tiles, concurrently);
        return true;
    }
}
