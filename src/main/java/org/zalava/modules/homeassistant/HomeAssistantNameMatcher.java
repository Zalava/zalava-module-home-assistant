package org.zalava.modules.homeassistant;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Accent-insensitive, punctuation-tolerant matching for Home Assistant names and IDs. */
final class HomeAssistantNameMatcher {
  private static final Pattern COMBINING_MARKS = Pattern.compile("\\p{M}+");
  private static final Pattern NON_ALNUM = Pattern.compile("[^\\p{L}\\p{N}]+");
  private static final Set<String> STOP_WORDS =
      Set.of(
          "a", "al", "an", "and", "at", "de", "del", "el", "en", "in", "la", "las", "los", "of",
          "on", "the", "to", "un", "una", "unas", "unos", "y");

  private HomeAssistantNameMatcher() {}

  /** Normalizes text by stripping diacritics, lowercasing, and collapsing separators to spaces. */
  static String normalize(String text) {
    if (text == null || text.isBlank()) {
      return "";
    }
    String decomposed = Normalizer.normalize(text, Normalizer.Form.NFD);
    String ascii = COMBINING_MARKS.matcher(decomposed).replaceAll("");
    return NON_ALNUM.matcher(ascii.toLowerCase(Locale.ROOT)).replaceAll(" ").strip();
  }

  /** Returns true when both strings normalize to the same non-empty sequence. */
  static boolean exactNormalizedMatch(String candidate, String query) {
    String normalizedQuery = normalize(query);
    return !normalizedQuery.isEmpty() && normalize(candidate).equals(normalizedQuery);
  }

  /**
   * Returns true when every significant token from {@code query} matches a token or stem in {@code
   * candidate}.
   */
  static boolean matchesTokens(String candidate, String query) {
    List<String> queryTokens = significantTokens(query);
    if (queryTokens.isEmpty()) {
      return false;
    }
    List<String> candidateTokens = rawTokens(candidate);
    if (candidateTokens.isEmpty()) {
      return false;
    }
    Set<String> candidateStems = new LinkedHashSet<>();
    for (String token : candidateTokens) {
      candidateStems.add(token);
      candidateStems.add(stem(token));
    }
    for (String queryToken : queryTokens) {
      if (!tokenMatchesAny(queryToken, candidateTokens, candidateStems)) {
        return false;
      }
    }
    return true;
  }

  private static boolean tokenMatchesAny(
      String queryToken, List<String> candidateTokens, Set<String> candidateStems) {
    String queryStem = stem(queryToken);
    if (candidateStems.contains(queryToken) || candidateStems.contains(queryStem)) {
      return true;
    }
    if (queryToken.length() < 3) {
      return false;
    }
    for (String candidateToken : candidateTokens) {
      if (candidateToken.contains(queryToken)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> significantTokens(String text) {
    List<String> tokens = rawTokens(text);
    List<String> filtered = new ArrayList<>(tokens.size());
    for (String token : tokens) {
      if (!STOP_WORDS.contains(token)) {
        filtered.add(token);
      }
    }
    return filtered.isEmpty() ? tokens : filtered;
  }

  private static List<String> rawTokens(String text) {
    String normalized = normalize(text);
    if (normalized.isEmpty()) {
      return List.of();
    }
    return List.of(normalized.split(" "));
  }

  private static String stem(String token) {
    if (token.length() > 4 && token.endsWith("ces")) {
      return token.substring(0, token.length() - 3) + "z";
    }
    if (token.length() > 4 && token.endsWith("es")) {
      return token.substring(0, token.length() - 2);
    }
    if (token.length() > 3 && token.endsWith("s")) {
      return token.substring(0, token.length() - 1);
    }
    return token;
  }
}
