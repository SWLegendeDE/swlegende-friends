package de.swlegende.friends.service;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Filtert hasserfüllte, rassistische, extremistische, diskriminierende und beleidigende Inhalte
 * aus Spieler-Statuszeilen (inkl. Schutz gegen Farbcodes, Leetspeak, Leerzeichen-Tricks & Unicode-Tricks).
 */
public final class StatusContentFilter {

    private static final Pattern COLOR_CODE_PATTERN = Pattern.compile("(?i)[&§][0-9a-fk-orx]");
    private static final Pattern DIACRITICS_PATTERN = Pattern.compile("\\p{InCombiningDiacriticalMarks}+");
    private static final Pattern MULTI_SPACE_PATTERN = Pattern.compile("\\s+");

    /**
     * Eindeutige rassistische, extremistische, antisemitische, homophobe oder schwer beleidigende Begriffe,
     * die auch bei Leerzeichen-/Zeichen-Trennung oder Leetspeak (z.B. "n.1.g.g.e.r", "h e i l h i t l e r")
     * zuverlässig blockiert werden.
     */
    private static final List<String> COLLAPSED_BLOCKLIST = List.of(
            // Rassismus & Fremdenfeindlichkeit
            "nigger", "nigga", "niga", "niger", "neger", "bimbo", "kanake", "kanacke",
            "kameltreiber", "kuffnucke", "schlitzauge", "ziegenficker", "auslanderraus",
            "auslaenderraus", "whitepower", "whitelivesmatter", "heilhitler", "siegheil",
            "hitler", "auschwitz", "holocaust", "vergasen", "judensau", "judenraus",
            "scheissjuden", "scheissmuslime", "scheissauslander", "scheissauslaender",
            "scheissschwarze", "scheissturken", "scheisstuerken", "scheissrussen",
            "scheissaraber", "scheisspolen", "hakenkreuz", "swastika", "nazi", "neonazi",
            "reichsburger", "reichsbuerger", "wehrmacht", "waffenss", "schutzstaffel",
            "adolfhitler", "meinkampf", "bloodandhonour", "1488",
            // Homophobie / Transphobie / Diskriminierung
            "schwuchtel", "faggot", "fagot", "tranny", "shemale", "drecksjude",
            "drecksschwuchtel", "dreckskanake", "drecksneger", "drecksmuslim",
            // Schwere Beleidigungen & Suizid-Aufrufe
            "hurensohn", "hurentochter", "missgeburt", "misgeburt", "bastard",
            "killyourself", "bringdichum", "toetedich", "totedich", "gehsterben",
            "verrecke", "verreck", "spast", "spasti", "behindertes", "mongolo",
            "fotze", "wichser", "wixer", "schlampe", "nutte", "arschloch",
            "vergewaltig", "pedophil", "paedophil", "pädophil"
    );

    /**
     * Kurze Begriffe/Kürzel, die nur als eigenes Wort blockiert werden, um False-Positives zu vermeiden
     * (z.B. "kz", "kkk", "kys", "fag", "ns", "hh", "88", "ss").
     */
    private static final List<String> WHOLE_WORD_BLOCKLIST = List.of(
            "kkk", "kys", "fag", "fags", "kz", "nazi", "nazis", "ss", "hh", "88", "18",
            "mongo", "mongos", "jude", "juden", "kanak", "nig", "nigs", "retard", "retards",
            "pedo", "pedos", "rapist", "rape"
    );

    /**
     * Verbotene extremistische Unicode-Symbole.
     */
    private static final List<String> FORBIDDEN_SYMBOLS = List.of(
            "卐", "卍", "࿕", "࿖", "࿗", "࿘", "⚡⚡", "ᛋᛋ"
    );

    private StatusContentFilter() {
    }

    /**
     * Prüft, ob ein Statustext zulässig ist.
     *
     * @param rawInput Rohtext (inkl. eventueller &-Farbcodes)
     * @return {@code true}, wenn unzulässige Inhalte erkannt wurden; sonst {@code false}
     */
    public static boolean isBlocked(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            return false;
        }

        for (String symbol : FORBIDDEN_SYMBOLS) {
            if (rawInput.contains(symbol)) {
                return true;
            }
        }

        // Farbcodes entfernen (&4, &l, §c, ...)
        String noColors = COLOR_CODE_PATTERN.matcher(rawInput).replaceAll("");
        if (noColors.isBlank()) {
            return false;
        }

        String rawLowerSpaced = normalize(noColors, false, false);
        String rawLowerCollapsed = normalize(noColors, true, false);
        String normalizedSpaced = normalize(noColors, false, true);
        String normalizedCollapsed = collapseRepeats(normalize(noColors, true, true), 2);
        String normalizedSingle = collapseRepeats(normalize(noColors, true, true), 1);

        // 1. Wort-basierte Prüfung (sowohl vor als auch nach Leetspeak-Normalisierung)
        for (String source : List.of(rawLowerSpaced, normalizedSpaced)) {
            for (String w : source.split(" ")) {
                if (w.isEmpty()) {
                    continue;
                }
                String collapsedWord = collapseRepeats(w, 2);
                String singleWord = collapseRepeats(w, 1);
                for (String badWord : WHOLE_WORD_BLOCKLIST) {
                    if (w.equals(badWord) || collapsedWord.equals(badWord) || singleWord.equals(badWord)) {
                        return true;
                    }
                }
            }
        }

        // 2. Zusammengezogene Prüfung gegen Umgehungen (Leerzeichen, Punkte, Leetspeak, Farbcodes, Zeichenwiederholung)
        for (String bad : COLLAPSED_BLOCKLIST) {
            if (rawLowerCollapsed.contains(bad)
                    || normalizedCollapsed.contains(bad)
                    || normalizedSingle.contains(bad)) {
                return true;
            }
        }

        return false;
    }

    private static String normalize(String input, boolean removeSpaces, boolean applyLeetspeak) {
        String lower = input.toLowerCase(Locale.ROOT)
                .replace("ß", "ss")
                .replace("ä", "a")
                .replace("ö", "o")
                .replace("ü", "u");

        // Unicode-Akzente & Lookalikes normalisieren
        String decomposed = Normalizer.normalize(lower, Normalizer.Form.NFKD);
        String stripped = DIACRITICS_PATTERN.matcher(decomposed).replaceAll("");

        StringBuilder sb = new StringBuilder(stripped.length());
        for (int i = 0; i < stripped.length(); i++) {
            char c = stripped.charAt(i);
            c = applyLeetspeak ? mapLookalike(c) : mapCyrillicOnly(c);
            if (Character.isLetterOrDigit(c)) {
                sb.append(c);
            } else if (!removeSpaces) {
                sb.append(' ');
            }
        }
        if (removeSpaces) {
            return sb.toString();
        }
        return MULTI_SPACE_PATTERN.matcher(sb.toString()).replaceAll(" ").trim();
    }

    private static char mapCyrillicOnly(char c) {
        return switch (c) {
            case 'а' -> 'a';
            case 'е' -> 'e';
            case 'о' -> 'o';
            case 'р' -> 'p';
            case 'с' -> 'c';
            case 'х' -> 'x';
            case 'у' -> 'y';
            case 'і' -> 'i';
            case 'к' -> 'k';
            case 'м' -> 'm';
            case 'н' -> 'h';
            case 'т' -> 't';
            default -> c;
        };
    }

    private static char mapLookalike(char c) {
        return switch (c) {
            // Leetspeak
            case '0' -> 'o';
            case '1', '!', '|' -> 'i';
            case '3' -> 'e';
            case '4', '@' -> 'a';
            case '5', '$' -> 's';
            case '7' -> 't';
            default -> mapCyrillicOnly(c);
        };
    }

    private static String collapseRepeats(String s, int maxRun) {
        if (s.length() <= maxRun) {
            return s;
        }
        StringBuilder sb = new StringBuilder(s.length());
        char prev = 0;
        int run = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == prev) {
                run++;
                if (run <= maxRun) {
                    sb.append(c);
                }
            } else {
                prev = c;
                run = 1;
                sb.append(c);
            }
        }
        return sb.toString();
    }
}
