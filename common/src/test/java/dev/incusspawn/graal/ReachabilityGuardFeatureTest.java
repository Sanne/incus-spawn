package dev.incusspawn.graal;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReachabilityGuardFeatureTest {

    private abstract static class AbstractBase {
        protected abstract String probe();
    }

    private static class ConcreteSub extends AbstractBase {
        @Override
        protected String probe() {
            return "ok";
        }

        @SuppressWarnings("unused")
        protected String probe(int arg) {
            return "ok:" + arg;
        }
    }

    @Test
    void findConcreteDeclaredMethodSkipsAbstractBaseAndFindsOverride() {
        assertNull(ReachabilityGuardFeature.findConcreteDeclaredMethod(AbstractBase.class, "probe"));
        var found = ReachabilityGuardFeature.findConcreteDeclaredMethod(ConcreteSub.class, "probe");
        assertNotNull(found);
        assertEquals(ConcreteSub.class, found.getDeclaringClass());
        assertEquals(2, ReachabilityGuardFeature.findConcreteDeclaredMethods(ConcreteSub.class, "probe").size());
    }

    @Test
    void everyGuardedApplicationClassAndMethodResolves() throws Exception {
        var loader = getClass().getClassLoader();
        var classes = new ArrayList<String>();
        classes.addAll(ReachabilityGuardFeature.LINUX_FORBIDDEN_CLASSES);
        classes.addAll(ReachabilityGuardFeature.MACOS_FORBIDDEN_CLASSES);
        classes.addAll(ReachabilityGuardFeature.PROXY_FORBIDDEN_CLASSES);
        classes.addAll(ReachabilityGuardFeature.PROXY_LINUX_FORBIDDEN_CLASSES);

        for (var className : classes) {
            assertNotNull(Class.forName(className, false, loader), "missing guarded class: " + className);
        }
        var methods = new ArrayList<ReachabilityGuardFeature.MethodTarget>();
        methods.addAll(ReachabilityGuardFeature.LINUX_FORBIDDEN_METHODS);
        methods.addAll(ReachabilityGuardFeature.PROXY_FORBIDDEN_METHODS);
        for (var target : methods) {
            var clazz = Class.forName(target.className(), false, loader);
            assertFalse(ReachabilityGuardFeature.findConcreteDeclaredMethods(clazz, target.methodName()).isEmpty(),
                    "missing guarded method: " + target.className() + "." + target.methodName() + "(..)");
        }
    }

    @Test
    void onlyIsxOwnClassesMustBeFound() {
        // A missing isx class was renamed, so the guard fails; a JDK or Quarkus class may be absent by design.
        for (var name : ReachabilityGuardFeature.LINUX_FORBIDDEN_CLASSES) {
            assertTrue(ReachabilityGuardFeature.isOwn(name), name);
        }
        assertFalse(ReachabilityGuardFeature.isOwn("io.quarkus.arc.Arc"));
        assertFalse(ReachabilityGuardFeature.isOwn("java.net.http.HttpClient"));
    }

    /**
     * The CLI's ArC checks name classes the native build never finds while the CLI stays CDI-free,
     * so their names are checked here, where the tests' class path holds ArC: a renamed class would
     * leave its check passing with ArC in the image.
     */
    @Test
    void theCdiCheckNamesAClassArcHas() throws Exception {
        for (var className : ReachabilityGuardFeature.CLI_FORBIDDEN_CLASSES) {
            assertNotNull(Class.forName(className, false, getClass().getClassLoader()), className);
        }
    }

    @Test
    void aMissingWindowsClassFailsTheCliBuildAndAMissingArcClassDoesNot() {
        // A bare mock finds no class, as when a library is absent or has renamed its class.
        var access = org.mockito.Mockito.mock(org.graalvm.nativeimage.hosted.Feature.AfterAnalysisAccess.class);
        var violations = new ArrayList<String>();
        ReachabilityGuardFeature.checkCliClasses(access, violations);
        assertEquals(ReachabilityGuardFeature.CLI_WINDOWS_ONLY_CLASSES.size(), violations.size(), violations::toString);
        for (var name : ReachabilityGuardFeature.CLI_WINDOWS_ONLY_CLASSES) {
            assertTrue(violations.stream().anyMatch(v -> v.contains(name)), name);
        }
    }
}
