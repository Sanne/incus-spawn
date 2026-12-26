package dev.incusspawn.command;

import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.ProjectConfig;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.BuildAccounts;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.nio.file.Path;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static dev.incusspawn.incus.Container.shellQuote;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "project",
        description = "Manage project templates",
        generateHelp = true,
        groupCommands = {
                ProjectCommand.Create.class,
                ProjectCommand.Update.class
        }
)
public class ProjectCommand extends BaseCommand {

    /** What the {@code isx project} build {@code buildName} carries from its copy on (#936, #3224). */
    static Map<String, String> projectBuild(String buildName) {
        return Map.of(
                Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT,
                Metadata.BUILD_NAME, buildName,
                // The parent's size is not the project template's, which is measured once it is built
                Metadata.DISK_REFERENCED, "");
    }

    @Override
    protected CommandResult doExecute() throws Exception {
        BuildOutput.results().println(commandInvocation.getHelpInfo());
        return CommandResult.SUCCESS;
    }

    /**
     * Runs the project's pre-build, if it has one, as agentuser. Returns false, after reporting
     * it, when it failed.
     */
    static boolean preBuild(IncusClient incus, String name, String preBuild) {
        if (preBuild == null || preBuild.isBlank()) return true;
        BuildOutput.stepStart(format("Running pre-build: %s", line(preBuild)));
        return GuestUpdate.finish(GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).loginShell("agentuser", preBuild).captureEnds().orThrow(), "pre-build");
    }

    @CommandDefinition(
            name = "create",
            description = "Create a project template from incus-spawn.yaml, the file in a project's directory that names its parent template, its repositories and its pre-build command",
            generateHelp = true
    )
    public static class Create extends BaseCommand {

        @Argument(required = true, description = "Name of the project template")
        String name;

        @Option(name = "config", completer = Completers.HostPath.class, description = "Path to incus-spawn.yaml (default: found from the current directory)")
        Path configPath;

        @Override
        protected CommandResult doExecute() throws Exception {
            return CommandResult.valueOf(create(RuntimeServices.incus(), loadConfig()));
        }

        /** A project template whose parent is deprecated says so, as {@code isx build} does (#1195, #1353). */
        private static Optional<ImageDef.Deprecation> deprecation(String imageName, String parent) {
            var project = new ImageDef();
            project.setName(imageName);
            project.setParent(parent);
            return ImageDef.deprecation(project, ImageDef.loadLayers(w -> { }).defs());
        }

        /**
         * Builds the template from {@code projectConfig} under a temporary name and, once that
         * succeeds, puts it in place of the one there was, as {@code isx build} does: a failed repo
         * clone or pre-build, or anything thrown on the way, fails the command, deletes the build and
         * leaves the previous template as it was (#1212). Returns the exit code.
         */
        int create(IncusClient incus, ProjectConfig projectConfig) {
            var imageName = name != null ? name : projectConfig.getName();

            if (imageName == null || imageName.isBlank()) {
                BuildOutput.error("project name is required (either as argument or in incus-spawn.yaml 'name' field).");
                return 1;
            }
            if (BuildCommand.reportUnbuildableName(imageName)) return 1;
            // No other isx works under the build's name meanwhile: each deletes what it finds there (#1760)
            var building = TemplateLock.building(imageName);
            if (building.isEmpty()) {
                BuildOutput.error(format("Another isx is building or updating %s.", line(imageName)),
                        literal("Create it once that is done."));
                return 1;
            }
            try (var held = building.get()) {
                return createHeld(incus, projectConfig, InstanceName.of(imageName));
            }
        }

        /** {@link #create} once this process alone works under the build's name ({@link TemplateLock#building}). */
        private static int createHeld(IncusClient incus, ProjectConfig projectConfig, InstanceName imageName) {
            var parent = projectConfig.getParent();
            // Read before the parent is locked: loading definitions is I/O the lock need not wait for
            var deprecation = deprecation(imageName.value(), parent);
            boolean exists;
            var buildName = InstanceName.of(imageName + BuildCommand.REBUILDING_SUFFIX);
            // Held from the lookup until the copy is made, so a rebuild of the parent cannot swap it
            // away meanwhile (#1212)
            try (var parentHeld = TemplateLock.reading(parent, BuildOutput.bound())) {
                if (!incus.exists(parent)) {
                    BuildOutput.error(format("parent image '%s' does not exist.", line(parent)),
                            format("Run 'isx build %s' first.", line(parent)));
                    return 1;
                }

                try (var block = BuildOutput.header(format("Creating project template %s", imageName))) {
                    BuildOutput.note(format("Parent: %s", line(parent)));
                    deprecation.ifPresent(BuildCommand::warnDeprecation);

                    exists = incus.exists(imageName.value());
                    if (exists) {
                        BuildOutput.note(format("'%s' already exists. It will be replaced if the create succeeds.", imageName));
                    }

                    if (BuildCommand.reportStrandedStorage(incus, imageName, buildName.value(), true)) return 1;
                    // What a create that died before its swap left behind; an instance none made there is not (#3224)
                    var leftover = BuildCommand.holderOf(incus, buildName.value());
                    if (BuildCommand.reportNameHeld(imageName, buildName, leftover)) return 1;
                    if (leftover != null) incus.delete(buildName.value(), true, leftover);
                    // After that delete: a create killed once it filled the pool would otherwise refuse every retry (#2555)
                    if (BuildCommand.reportPoolTooFull(incus, "create", imageName)) return 1;
                    try (var working = WorkingCopy.of(incus, imageName, buildName)) {
                        if (!copyAndBuild(working, parentHeld, incus, buildName, imageName, parent, projectConfig)) {
                            BuildOutput.stepStart("Deleting the incomplete template");
                            incus.delete(buildName.value(), true);
                            BuildOutput.stepDone();
                            BuildOutput.error(format(exists ? "project template %s was not replaced; the previous one is kept."
                                            : "project template %s was not created.", imageName),
                                    literal("Fix the failure above and run 'isx project create' again."));
                            return 1;
                        }
                        // Measured before the swap deletes the previous template's subvolume, as a build's is
                        var referenced = BuildCommand.probeReferencedSize(incus, buildName.value());
                        // Not deleted if this fails: by then it may be the only build there is
                        TemplateLock.replaceIf(incus, buildName.value(), imageName.value(), BuildOutput.bound(), () -> {
                            working.release();
                            return true;
                        }, () -> {});
                        BuildCommand.stampReferencedSize(incus, imageName.value(), referenced);
                    }
                    block.success(format("Project template %s created", imageName));
                    return 0;
                }
            }
        }

        /**
         * Copies {@code parent}, held by {@code parentHeld} until the copy is made, and builds the
         * copy; false when a step failed, and nothing is left of a copy whose build threw.
         */
        private static boolean copyAndBuild(WorkingCopy working, TemplateLock.Held parentHeld, IncusClient incus,
                                            InstanceName buildName, InstanceName imageName, String parent,
                                            ProjectConfig projectConfig) {
            try {
                var machineType = incus.machineType(parent);
                BuildOutput.stepStart(format("Cloning from %s", line(parent)));
                // Untrusted from the copy on, and for good: what a project's setup ran is never
                // its parent template, done or not (#936)
                working.make(() -> incus.copy(parent, buildName.value(), projectBuild(buildName.value())));
                // Copied: another isx's rebuild of the parent may go ahead
                parentHeld.close();
                // The parent's own settings are the project template's, but not its Secure Boot
                if (machineType == MachineType.VM) InstanceLifecycle.disableSecureBoot(incus, buildName.value());
                return build(incus, buildName, imageName.value(), parent, machineType, projectConfig);
            } catch (RuntimeException e) {
                try {
                    // Only its own: a copy refused because another instance took the name made nothing (#3224)
                    BuildCommand.deleteIfMadeByBuild(incus, buildName.value());
                } catch (RuntimeException deleteFailed) {
                    e.addSuppressed(deleteFailed);
                }
                throw e;
            }
        }

        /**
         * Starts and builds {@code buildName}, just copied from {@code parent}, into the template
         * {@code imageName}, and stops it; false, after the failed step reported why, when one failed.
         */
        private static boolean build(IncusClient incus, InstanceName buildName, String imageName, String parent,
                                     MachineType machineType, ProjectConfig projectConfig) {
            try (var credentials = BuildAccounts.project(incus, buildName.value())) {
                credentials.start(machineType);
                BuildOutput.stepDone();
                // The clones need the network, and the guest's DHCP lease may not be in place yet
                // (#1734). An address only: create runs no dnf, so it never needs the Fedora mirror
                BuildOutput.stepStart("Waiting for network");
                var offline = GuestNetwork.waitForAddress(incus, buildName.value(), machineType);
                if (offline != null) {
                    BuildOutput.stepFail(TerminalText.guest(SecretRedactor.scrubGuest(offline)));
                    return false;
                }
                BuildOutput.stepDone();

                // Clone repos
                for (var repo : projectConfig.getRepos()) {
                    BuildOutput.stepStart(format("Cloning %s", line(repo)));
                    var cloned = GuestExec.in(incus, buildName.value()).unbounded(GuestExec.BUILD_STEP)
                            .loginShell("agentuser", "git clone " + shellQuote(repo)).captureEnds().orThrow();
                    if (!GuestUpdate.finish(cloned, "git clone " + repo)) return false;
                }

                if (!preBuild(incus, buildName.value(), projectConfig.getPreBuild())) return false;
                GuestUpdate.emptyTmp(incus, buildName);

                InstanceLifecycle.tagMetadata(incus, buildName.value(), Metadata.TYPE_PROJECT, parent);
                incus.configSet(buildName.value(), Metadata.PROJECT, imageName);

                return true;
            }
        }

        private ProjectConfig loadConfig() {
            if (configPath != null) {
                return ProjectConfig.load(configPath);
            }
            var found = ProjectConfig.findInDirectory(Path.of("."));
            if (found != null) {
                return found;
            }
            BuildOutput.error("no incus-spawn.yaml found.", "Use --config to specify one.");
            System.exit(1);
            return null;
        }

    }

    @CommandDefinition(
            name = "update",
            description = "Update a project template's system packages, repositories and dependencies",
            generateHelp = true
    )
    public static class Update extends BaseCommand {

        @Argument(required = true, completer = Completers.Project.class, description = "Name of the project template to update")
        String name;

        @Option(name = "config", completer = Completers.HostPath.class, description = "Path to incus-spawn.yaml (default: found from the current directory, and it must name this template)")
        Path configPath;

        @Override
        protected CommandResult doExecute() throws Exception {
            var projectConfig = configPath != null ? ProjectConfig.load(configPath) : ProjectConfig.findInDirectory(Path.of("."));
            return CommandResult.valueOf(update(RuntimeServices.incus(), projectConfig));
        }

        /**
         * Updates the template, re-running {@code projectConfig}'s pre-build when there is one,
         * in a copy that replaces it only once every step succeeded, and returns the exit code. A
         * config found in the working directory rather than named
         * with --config must name this template, or it may be another project's pre-build.
         */
        int update(IncusClient incus, ProjectConfig projectConfig) {
            if (!incus.exists(name)) {
                BuildOutput.error(format("image '%s' does not exist.", line(name)));
                return 1;
            }
            if (configPath == null && projectConfig != null && projectConfig.getName() != null && !projectConfig.getName().equals(name)) {
                BuildOutput.error(format("the incus-spawn.yaml found here is for project '%s', not '%s'.",
                                line(projectConfig.getName()), line(name)),
                        format("Use --config to name the one for '%s'.", line(name)));
                return 1;
            }

            var template = InstanceName.of(name);
            try (var block = BuildOutput.header(format("Updating project template %s", template))) {
                var failedSteps = new ArrayList<String>();
                // In a copy that replaces the template only once every step succeeded (#1760)
                var result = TemplateUpdate.run(incus, template, incus.readInstance(name), copy -> {
                    runSteps(incus, InstanceName.of(copy), projectConfig, failedSteps);
                    return failedSteps.isEmpty();
                });

                if (!failedSteps.isEmpty()) {
                    BuildOutput.warn(format("Failed: %s. Re-run 'isx project update %s' to retry.",
                            line(String.join(", ", failedSteps)), template));
                    return 1;
                }
                if (result != TemplateUpdate.Result.UPDATED) return 1;
                block.success(format("Project template %s updated", template));

                return 0;
            }
        }

        /** Runs the update's steps in {@code copy}, adding each that failed to {@code failedSteps}. */
        private static void runSteps(IncusClient incus, InstanceName copy, ProjectConfig projectConfig, List<String> failedSteps) {
            // Attach the shared DNF cache before BuildAccounts.project reads the copy so its ETag is current
            GuestUpdate.attachDnfCache(incus, copy);
            boolean cacheDetached = false;
            try {
                var machineType = incus.machineType(copy.value());
                var flushes = GuestUpdate.flushes(incus, copy.value(), machineType);
                try (var credentials = BuildAccounts.project(incus, copy.value())) {
                    credentials.start(machineType);
                    // Every step below needs the network: without one, each would only fail the same way
                    if (!GuestUpdate.network(incus, copy.value(), machineType)) {
                        failedSteps.add("network wait");
                    } else {
                        if (!GuestUpdate.system(incus, copy.value(), flushes)) failedSteps.add("system update");
                        // Before the project's own pre-build, which has no need of the volume every build shares
                        cacheDetached = GuestUpdate.detachDnfCache(incus, copy, machineType);
                        // Update globally installed npm packages (coding tools, etc.)
                        if (!NpmUpdate.run(incus, copy.value())) failedSteps.add("npm update");
                        // Git fetch in all repos: no prime runs here, so no checkout moves (#3285)
                        if (!GuestUpdate.gitRepos(incus, copy.value(), false)) failedSteps.add("git fetch");

                        // Re-run pre-build if config available
                        if (projectConfig != null && !preBuild(incus, copy.value(), projectConfig.getPreBuild())) {
                            failedSteps.add("pre-build");
                        }
                    }
                    GuestUpdate.cleanCaches(incus, copy);
                    // The last command in the guest before its cleanup: what the update wrote is on disk before the swap
                    if (failedSteps.isEmpty() && !GuestUpdate.restoreFlushes(flushes)) failedSteps.add("flush to disk");
                }
            } finally {
                // The credentials' close stopped the copy
                if (!cacheDetached && !GuestUpdate.detachDnfCacheOnceStopped(incus, copy)) failedSteps.add("DNF cache detach");
            }
        }

    }
}
