package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.workshop.StagingStore;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** A {@link WorkshopDesk} run in a project that defines a template of its own, for the TUI's tests. */
public final class ShadowedWorkshopDesk {

    private ShadowedWorkshopDesk() {}

    /** A desk whose directory's project, under {@code dir}, has its own {@code template}. */
    public static WorkshopDesk of(StagingStore store, Path dir, String template) {
        return new WorkshopDesk(store, new WorkshopReview(store, null, false) {
            @Override
            Map<String, ImageDef> buildDefs() {
                var theirs = new ImageDef();
                theirs.setName(template);
                theirs.setSource(dir.resolve(".incus-spawn/images/" + template + ".yaml").toString());
                var defs = new LinkedHashMap<>(super.buildDefs());
                defs.put(template, theirs);
                return defs;
            }
        });
    }
}
