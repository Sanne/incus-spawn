package dev.incusspawn.config;

import java.nio.file.Path;

/**
 * Where an {@link ImageDef} came from, which isx sets as it loads one and never reads from YAML.
 *
 * <p>{@code transient} for the reason {@link UndeclaredKeys}' map is: a key named {@code source} or
 * {@code projectRoot} in a template gets the unknown-key warning (#1889).
 */
abstract class DefinitionOrigin extends MappedDefinition {

    /** What a warning about a key isx sets itself ends with. */
    static final String SET_BY_ISX = ", a file's value is ignored (#765)";

    private transient String source = "unknown";

    /**
     * The project directory of a project-local definition ({@code .incus-spawn/images/} in the
     * working directory), null for every trusted layer. Such a definition arrives with whatever
     * repository was cloned, so its host-resources are confined to this directory (#765).
     * Never read from YAML: a definition must not be able to vouch for itself.
     */
    private transient Path projectRoot;

    /** Whether loading filled {@code type} in from the parent, so the definition does not say it itself. */
    private transient boolean typeInherited;

    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }
    public Path getProjectRoot() { return projectRoot; }
    public void setProjectRoot(Path projectRoot) { this.projectRoot = projectRoot; }
    boolean isTypeInherited() { return typeInherited; }
    void setTypeInherited() { typeInherited = true; }

    /** A template that sets either key itself is told why its value is not used. */
    @Override
    protected String hint(String key) {
        return switch (normalized(key)) {
            case "source" -> "'source' is set by isx" + SET_BY_ISX;
            case "projectroot", "project-root" -> "'projectRoot' is set by isx" + SET_BY_ISX;
            default -> null;
        };
    }
}
