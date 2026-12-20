package com.inventoryerp.performance;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The English texts of the server that the web client lists for its translations, read from the client's sources. */
public final class WebTexts {

    private static final Pattern PHRASE = Pattern.compile("\\btx\\('((?:[^'\\\\]|\\\\.)*)'\\)");

    private WebTexts() {}

    public static Set<String> known() {
        Set<String> out = new HashSet<>();
        for (String file : new String[] {"pages/performance/built-in.ts", "features/performance/report-words.ts"}) {
            try {
                Matcher m = PHRASE.matcher(Files.readString(Path.of("../web/src", file)));
                while (m.find()) {
                    out.add(m.group(1).replaceAll("\\\\(.)", "$1"));
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        return out;
    }
}
