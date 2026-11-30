package cc.watchneko.manager;

import ac.grim.grimac.api.AbstractCheck;
import cc.watchneko.checks.CheckData;
import cc.watchneko.checks.impl.autoclicker.AutoclickerB;
import cc.watchneko.checks.impl.movement.NoSlowC;
import cc.watchneko.checks.impl.prediction.Phase;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class PunishmentManagerTest {

    @Test
    void bundledDefaultsEnablePhaseInItsOwnGroup() throws IOException {
        CheckData checkData = Phase.class.getAnnotation(CheckData.class);
        AbstractCheck phase = new NamedCheck(checkData.name(), checkData.alternativeName());

        for (String language : List.of("en", "zh")) {
            Map<?, ?> groups = (Map<?, ?>) readDefaults("punishments", language).get("Punishments");
            assertEquals(List.of("Phase"), matchingGroups(phase, groups), language);
        }
    }

    @Test
    void bundledDefaultsEnableSlowdownAndAttackIntervalsIndividually() throws IOException {
        var expectedGroups = Map.of(NoSlowC.class, "NoSlow", AutoclickerB.class, "InputTiming");
        for (String language : List.of("en", "zh")) {
            Map<?, ?> config = readDefaults("config", language);
            Map<?, ?> groups = (Map<?, ?>) readDefaults("punishments", language).get("Punishments");
            assertEquals(false, config.get("experimental-checks"), language);
            for (var entry : expectedGroups.entrySet()) {
                CheckData data = entry.getKey().getAnnotation(CheckData.class);
                assertFalse(data.requiresExperimentalChecks(), data.name());
                assertEquals(true, ((Map<?, ?>) config.get(data.name())).get("enabled"), data.name());
                var check = new NamedCheck(data.name(), data.alternativeName());
                assertEquals(List.of(entry.getValue()), matchingGroups(check, groups), data.name());
            }
        }
    }

    private static Map<?, ?> readDefaults(String file, String language) throws IOException {
        try (var input = PunishmentManagerTest.class.getResourceAsStream("/" + file + "/" + language + ".yml")) {
            return new Yaml().load(input);
        }
    }

    private static List<Object> matchingGroups(AbstractCheck check, Map<?, ?> groups) {
        List<Object> matchingGroups = new ArrayList<>();
        for (var entry : groups.entrySet()) {
            Map<?, ?> group = (Map<?, ?>) entry.getValue();
            List<String> selectors = ((List<?>) group.get("checks")).stream().map(String.class::cast).toList();
            if (PunishmentManager.selectChecks(List.of(check), selectors).contains(check)) {
                matchingGroups.add(entry.getKey());
            }
        }
        return matchingGroups;
    }

    @Test
    void broadGroupsDoNotEnableChecksThatRequireTheirFullName() {
        AbstractCheck existing = new NamedCheck("AutoclickerA", "UNKNOWN");
        AbstractCheck newCheck = new ExplicitCheck("AutoclickerC", "UNKNOWN");
        assertEquals(List.of(existing), PunishmentManager.selectChecks(List.of(existing, newCheck), List.of("Autoclicker")));
        assertEquals(List.of(), PunishmentManager.selectChecks(List.of(newCheck), List.of("UNKNOWN")));
    }

    @Test
    void fullNamesAndAliasesCanOptInWithNormalExclusions() {
        AbstractCheck check = new ExplicitCheck("AimX", "PreciseAim");
        List<AbstractCheck> checks = List.of(check);
        assertEquals(List.of(check), PunishmentManager.selectChecks(checks, List.of("aImX")));
        assertEquals(List.of(check), PunishmentManager.selectChecks(checks, List.of("preciseaim")));
        assertEquals(List.of(), PunishmentManager.selectChecks(checks, List.of("precise")));
        assertEquals(List.of(), PunishmentManager.selectChecks(checks, List.of("AimX", "!Aim")));
        assertEquals(List.of(), PunishmentManager.selectChecks(checks, List.of("!Aim", "AimX")));
    }

    private static class NamedCheck implements AbstractCheck {
        private final String name;
        private final String alias;

        NamedCheck(String name, String alias) {
            this.name = name;
            this.alias = alias;
        }

        @Override
        public String getCheckName() {
            return name;
        }

        @Override
        public String getAlternativeName() {
            return alias;
        }

        @Override
        public double getViolations() {
            throw new UnsupportedOperationException();
        }

        @Override
        public long getLastViolationTime() {
            throw new UnsupportedOperationException();
        }

        @Override
        public double getDecay() {
            throw new UnsupportedOperationException();
        }

        @Override
        public double getSetbackVL() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isExperimental() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String getConfigName() {
            return name;
        }

        @Override
        public void reload() {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean isEnabled() {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setEnabled(boolean enabled) {
            throw new UnsupportedOperationException();
        }
    }

    @CheckData(requiresExactPunishmentMatch = true)
    private static final class ExplicitCheck extends NamedCheck {
        ExplicitCheck(String name, String alias) {
            super(name, alias);
        }
    }
}
