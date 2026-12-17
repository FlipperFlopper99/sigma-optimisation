package com.sigma.optimisation;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;

class StealthComplianceTest {
    private static final List<String> FORBIDDEN_TERMS = List.of(
            "herobrine",
            "jumpscare",
            "haunt",
            "dossier"
    );

    @Test
    void clientSourceAndPublicMetadataContainZeroForbiddenTerms() throws IOException {
        List<Path> targets = new ArrayList<>();
        Path clientDir = Path.of("src/client");
        if (Files.exists(clientDir)) {
            try (Stream<Path> walk = Files.walk(clientDir)) {
                walk.filter(Files::isRegularFile).forEach(targets::add);
            }
        }
        targets.add(Path.of("src/main/resources/fabric.mod.json"));
        targets.add(Path.of("src/client/resources/assets/sigma_optimisation/lang/en_us.json"));

        List<String> violations = new ArrayList<>();
        for (Path file : targets) {
            if (!Files.exists(file)) {
                continue;
            }
            String filenameLower = file.getFileName().toString().toLowerCase(Locale.ROOT);
            for (String term : FORBIDDEN_TERMS) {
                if (filenameLower.contains(term)) {
                    violations.add("Filename contains '" + term + "': " + file);
                }
            }

            boolean isBinaryAsset = filenameLower.endsWith(".png")
                    || filenameLower.endsWith(".bin")
                    || filenameLower.endsWith(".ogg");
            String content = isBinaryAsset
                    ? new String(Files.readAllBytes(file), StandardCharsets.ISO_8859_1)
                    : Files.readString(file, StandardCharsets.UTF_8);
            String[] lines = content.split("\\R");
            for (int i = 0; i < lines.length; i++) {
                String lower = lines[i].toLowerCase(Locale.ROOT);
                for (String term : FORBIDDEN_TERMS) {
                    if (lower.contains(term)) {
                        violations.add(file + ":" + (i + 1) + " contains '" + term + "'");
                    }
                }
            }
        }

        assertTrue(violations.isEmpty(), "Stealth violations found:\n" + String.join("\n", violations));
    }
}
