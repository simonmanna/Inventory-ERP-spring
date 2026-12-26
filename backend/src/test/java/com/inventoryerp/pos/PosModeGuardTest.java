package com.inventoryerp.pos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ADR-S098 / C4: POS code reads capabilities ({@code PosCapabilities}, web {@code usePosCapabilities}), never compares a
 * mode name. A mode literal compared next to {@code posMode} / {@code pos.mode} is allowed only in the resolver, the
 * terminal router and the places that validate an incoming mode value.
 */
class PosModeGuardTest {

    static final Pattern MODE_COMPARE = Pattern.compile(
            "(posMode|pos\\.mode|\\bmode\\b)[^;\\n]*(===?|!==?|\\.equals\\()\\s*['\"]?(cafe|retail|rental|restaurant|takeaway|bar|erp|hotel)['\"]"
                    + "|['\"](cafe|retail|rental|restaurant|takeaway|bar|erp|hotel)['\"]\\s*(===?|!==?)\\s*posMode"
                    + "|\"(cafe|retail|rental|restaurant|takeaway|bar|erp|hotel)\"\\.equals\\((posMode|mode)\\b"
                    // #111: a raw mode in a list check (`modes.includes(posMode)`) misses the new modes
                    + "|\\.includes\\((posMode|mode)\\)");

    static final Set<String> ALLOWED = Set.of(
            "PosCapabilities.java", // the resolver
            "SyncPushService.java", // validates a device's setting.set value
            "OrdersService.java", // pre-existing (orders module): mode → catalogue source, menu for every new mode
            "Terminal.tsx", // the terminal router (cafe / retail / rental shells)
            "capabilities.ts"); // the web resolver mirror

    @Test
    @DisplayName("no POS mode-name comparisons outside the capability resolver")
    void noModeComparisons() throws IOException {
        List<String> hits = new ArrayList<>();
        scan(Path.of("src/main/java"), hits);
        Path web = Path.of("../web/src");
        if (Files.isDirectory(web)) {
            scan(web, hits);
        }
        assertThat(hits).as("compare capabilities, not posMode").isEmpty();
    }

    private static void scan(Path root, List<String> hits) throws IOException {
        try (Stream<Path> files = Files.walk(root)) {
            for (Path f : files.filter(p -> p.toString().matches(".*\\.(java|ts|tsx)$")).toList()) {
                String name = f.getFileName().toString();
                if (ALLOWED.contains(name) || f.toString().contains("__tests__") || f.toString().contains("node_modules")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(f);
                for (int i = 0; i < lines.size(); i++) {
                    if (MODE_COMPARE.matcher(lines.get(i)).find()) {
                        hits.add(f + ":" + (i + 1) + " " + lines.get(i).trim());
                    }
                }
            }
        }
    }
}
