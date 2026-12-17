package by.beloil.ai.mdm.retrieval;

import by.beloil.ai.mdm.config.StopWordsProvider;
import com.google.inject.Inject;
import com.google.inject.Singleton;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Component for normalizing raw and canonical Russian/English industrial nomenclature strings
 * into clean canonical forms, stemmed word tokens, and numeric/code signatures.
 *
 * <pre>
 * Normalization pipeline:
 *   1. Lowercase ({@link Locale#ROOT}), {@code 'ё' -> 'е'}, {@code ',' -> '.'}
 *   2. Dimension separator unification: {@code "12х50"} / {@code "12*50"} -> {@code "12x50"}
 *   3. Punctuation stripping while preserving decimal points strictly between digits ({@code "1.5"})
 *   4. Letter-digit boundary splitting: {@code "М12х50"} -> {@code "м 12 x 50"}, {@code "АИ92"} -> {@code "аи 92"}
 *   5. Stop-word filtering and light Russian inflectional stemming (words >= 5 chars, min stem 4)
 * </pre>
 */
@Singleton
public class TextNormalizer {

    /** Separates letter-to-digit and digit-to-letter transitions (e.g., "М12х50" -> "М 12 х 50", "АИ92" -> "АИ 92"). */
    private static final Pattern LETTER_DIGIT_BOUNDARY =
            Pattern.compile("(?<=[\\p{L}])(?=[0-9])|(?<=[0-9])(?=[\\p{L}])");

    /**
     * Replaces punctuation and special symbols with whitespace while preserving decimal dots/commas
     * strictly between digits (e.g., "1.5" is kept, while "100." or "неочищ." becomes "100" / "неочищ").
     */
    private static final Pattern NON_ALPHANUMERIC =
            Pattern.compile("(?<![0-9])[.,]|[.,](?![0-9])|[^\\p{L}0-9.,]+");

    private static final Pattern MULTIPLE_SPACES = Pattern.compile("\\s+");

    /**
     * Common Russian nominal and adjectival inflectional endings ordered from longest (3 chars) to shortest (1 char).
     * Applied only to pure Cyrillic words of length >= 5 while preserving a stem of at least 4 characters.
     */
    private static final List<String> RUSSIAN_ENDINGS = List.of(
            // 3-char endings
            "ого", "его", "ому", "ему", "ыми", "ими", "ами", "ями", "ием", "иям", "иях",
            // 2-char endings
            "ый", "ий", "ой", "ая", "яя", "ое", "ее", "ые", "ие",
            "ом", "ем", "ым", "им", "ой", "ей", "ую", "юю",
            "ов", "ев", "ам", "ям", "ах", "ях", "ия", "ии", "ию",
            // 1-char endings
            "а", "я", "ы", "и", "у", "ю", "е", "о", "ь"
    );

    private final Set<String> stopWords;

    /**
     * Guice constructor injecting normalized stop words from {@link StopWordsProvider}.
     *
     * @param stopWordsProvider provider holding normalized domain stop words
     */
    @Inject
    public TextNormalizer(StopWordsProvider stopWordsProvider) {
        this.stopWords = stopWordsProvider.getStopWords();
    }

    /**
     * Default constructor with empty stop words (convenient for standalone unit tests).
     */
    public TextNormalizer() {
        this.stopWords = Set.of();
    }

    /**
     * Produces a cleaned, lowercase string suitable for character-level similarity (e.g., Jaro-Winkler).
     *
     * @param input raw or canonical nomenclature string
     * @return normalized lowercase string, or empty string if input is {@code null} or blank
     */
    public String normalizeString(String input) {
        if (input == null || input.isBlank()) {
            return "";
        }
        String s = input.toLowerCase(Locale.ROOT)
                .replace('ё', 'е')
                .replace(',', '.');

        // Unify Cyrillic 'х' and Latin 'x' / '*' used as dimension separators between numbers (e.g. 12х50 -> 12x50)
        s = s.replaceAll("(?<=[0-9])\\s*[хx*]\\s*(?=[0-9])", "x");
        s = NON_ALPHANUMERIC.matcher(s).replaceAll(" ");
        return MULTIPLE_SPACES.matcher(s).replaceAll(" ").trim();
    }

    /**
     * Tokenizes raw input text into deduplicated normalized (and lightly stemmed) terms.
     *
     * @param input raw or canonical nomenclature string
     * @return immutable list of deduplicated normalized tokens
     */
    public List<String> tokenize(String input) {
        return tokenizeNormalized(normalizeString(input));
    }

    /**
     * Tokenizes an already normalized string, avoiding redundant regex cleanup.
     *
     * @param normalized pre-normalized string produced by {@link #normalizeString(String)}
     * @return immutable list of deduplicated normalized tokens
     */
    public List<String> tokenizeNormalized(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return Collections.emptyList();
        }

        // Split "м12" -> "м 12", "аи92" -> "аи 92", "12x50" -> "12 x 50"
        String separated = LETTER_DIGIT_BOUNDARY.matcher(normalized).replaceAll(" ");
        String[] rawTokens = MULTIPLE_SPACES.matcher(separated).replaceAll(" ").trim().split(" ");

        Set<String> uniqueTokens = new LinkedHashSet<>(rawTokens.length);
        for (String token : rawTokens) {
            if (token.isEmpty() || stopWords.contains(token)) {
                continue;
            }
            if (token.length() == 1 && !Character.isDigit(token.charAt(0)) && !token.equals("м") && !token.equals("m")) {
                continue;
            }
            String stemmed = stemRussianWord(token);
            if (!stemmed.isEmpty() && !stopWords.contains(stemmed)) {
                uniqueTokens.add(stemmed);
            }
        }
        return List.copyOf(uniqueTokens);
    }

    /**
     * Lightly stems pure Cyrillic words of length >= 5 by stripping common case/gender/number endings
     * while guaranteeing a remaining stem of at least 4 characters.
     *
     * <pre>
     * Examples:
     *   "ступица" / "ступицы"       -> "ступиц"
     *   "резиновая" / "резиновый"   -> "резинов"
     *   "контрэтикетка" / "...ки"   -> "контрэтикетк"
     *   "диск" / "DC108" / "100"    -> unchanged (too short or non-Cyrillic)
     * </pre>
     *
     * @param token lowercase token to stem
     * @return stemmed Cyrillic root, or original token if ineligible
     */
    public static String stemRussianWord(String token) {
        if (token == null || token.length() < 5 || !isPureCyrillic(token)) {
            return token;
        }

        for (String ending : RUSSIAN_ENDINGS) {
            int stemLen = token.length() - ending.length();
            if (stemLen >= 4 && token.endsWith(ending)) {
                return token.substring(0, stemLen);
            }
        }
        return token;
    }

    private static boolean isPureCyrillic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 'а' || c > 'я') {
                return false;
            }
        }
        return true;
    }

    /**
     * Extracts numeric tokens (dimensions, voltages, weights, grades) from a token list.
     *
     * @param tokens list of normalized tokens
     * @return immutable set of tokens containing at least one digit
     */
    public Set<String> extractNumericTokens(List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> numbers = new LinkedHashSet<>();
        for (String token : tokens) {
            if (containsDigit(token)) {
                numbers.add(token);
            }
        }
        return Set.copyOf(numbers);
    }

    private static boolean containsDigit(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isDigit(s.charAt(i))) {
                return true;
            }
        }
        return false;
    }
}

