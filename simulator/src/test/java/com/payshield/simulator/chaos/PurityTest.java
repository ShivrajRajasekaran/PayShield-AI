package com.payshield.simulator.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** ml-training reuses this package with every simulator dependency excluded, so it must stay plain Java. */
class PurityTest {
    @Test void chaosPackageImportsNothingOutsideTheJdkAndItself() throws Exception {
        try (var files = Files.list(Path.of("src/main/java/com/payshield/simulator/chaos"))) {
            assertThat(files.filter(p -> p.toString().endsWith(".java"))).isNotEmpty().allSatisfy(p ->
                assertThat(Files.readAllLines(p)).filteredOn(l -> l.startsWith("import "))
                    .allMatch(l -> l.matches("import (static )?java\\..*") || l.startsWith("import com.payshield.simulator.chaos.")));
        }
    }
}
