package com.dictalab.teacher;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

final class TeacherListeningFacts {
    private static final String[] EN_NUMBERS = "zero one two three four five six seven eight nine ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen twenty".split(" ");
    private static final String[] VI_NUMBERS = "0,một,hai,ba,bốn,năm,sáu,bảy,tám,chín,mười,mười một,mười hai".split(",");
    private static final Set<String> CONNECTORS = Set.of("ở", "tại", "lúc", "vào", "và", "cái", "chiếc");
    private static final Pattern TIME = Pattern.compile(
            "(?:at |by |from )?(\\d{1,2})(?: giờ| o clock)?(?: (\\d{1,2})(?: phút)?)?(?: (am|pm|sáng|chiều|tối))?");
    private static final Pattern LITERAL_QUESTION = Pattern.compile(
            "(?U)\\b(?:mấy giờ|giờ nào|bao nhiêu giờ|số mấy|số nào|số bao nhiêu|bao nhiêu người|bao nhiêu cái|tên gì|tên nào|mã gì|mã nào)\\b");
    private static final Pattern NEGATION = Pattern.compile(
            "(?U)\\b(?:not|never|except|instead of|rather than|không|không phải|chứ không)"
            + "(?: (?:at|by|from|in|on|the|a|lúc|vào|ở|tại))*$");

    private TeacherListeningFacts() {}

    static boolean supports(String kind, String question, String spoken, String quote, String answer) {
        if (!asserted(spoken, quote)) return false;
        String key = words(answer);
        String citation = words(quote);
        return switch (kind) {
            case "TIME" -> sameTime(quote, answer);
            case "NUMBER" -> numberWords(citation, EN_NUMBERS).matches("[0-9]{1,4}")
                    && numberWords(citation, EN_NUMBERS).equals(key.equals("không") ? "0" : numberWords(key, VI_NUMBERS));
            case "NAME" -> quote.matches("[\\p{Lu}\\p{N}][\\p{L}\\p{M}\\p{N} .'-]{0,60}") && citation.equals(key);
            // shortcut: validate literal evidence for translated facts, add semantic judging only if quality samples require it.
            case "DETAIL" -> !citation.isEmpty() && !key.isEmpty()
                    && !LITERAL_QUESTION.matcher(words(question)).find()
                    && !words(question).matches("ai(?: |$).*");
            default -> false;
        };
    }

    private static boolean asserted(String spoken, String quote) {
        for (int from = 0, at; (at = spoken.indexOf(quote, from)) >= 0; from = at + quote.length()) {
            int end = at + quote.length();
            if ((at > 0 && Character.isLetterOrDigit(spoken.charAt(at - 1)))
                    || (end < spoken.length() && Character.isLetterOrDigit(spoken.charAt(end)))) continue;
            if (!NEGATION.matcher(words(spoken.substring(0, at))).find()) return true;
        }
        return false;
    }

    private static boolean sameTime(String quote, String answer) {
        String en = words(quote).replaceAll("(?U)\\bthirty\\b", "30")
                .replaceAll("(?U)\\bforty\\b", "40").replaceAll("(?U)\\bfifty\\b", "50");
        if (en.startsWith("half past ")) en = en.substring(10) + " 30";
        var source = TIME.matcher(numberWords(en.replace("a m", "am").replace("p m", "pm"), EN_NUMBERS));
        var target = TIME.matcher(vietnameseTime(answer));
        if (!validTime(source) || !validTime(target)) return false;
        if (source.group(3) == null && target.group(3) != null && Integer.parseInt(source.group(1)) <= 12) return false;
        return hour(source.group(1), source.group(3)) == hour(target.group(1), target.group(3))
                && Integer.parseInt(source.group(2) == null ? "0" : source.group(2))
                == Integer.parseInt(target.group(2) == null ? "0" : target.group(2))
                && (source.group(3) == null || target.group(3) != null || Integer.parseInt(target.group(1)) > 12);
    }

    private static boolean validTime(Matcher time) {
        if (!time.matches()) return false;
        int hour = Integer.parseInt(time.group(1));
        return (time.group(3) == null ? hour <= 23 : hour >= 1 && hour <= 12)
                && (time.group(2) == null || Integer.parseInt(time.group(2)) <= 59);
    }

    private static int hour(String value, String meridiem) {
        int hour = Integer.parseInt(value);
        if (meridiem == null) return hour;
        return hour % 12 + (Set.of("pm", "chiều", "tối").contains(meridiem) ? 12 : 0);
    }

    private static String vietnameseTime(String value) {
        String uniform = lower(value).replaceAll("(?<=\\d)\\s*[:h]\\s*(?=\\d)", " giờ ")
                .replaceAll("(?U)(?<=\\d)\\s*h\\b", " giờ");
        return numberWords(words(uniform).replaceAll("(?U)\\bgiờ rưỡi\\b", "giờ 30"), VI_NUMBERS);
    }

    private static String numberWords(String value, String[] dictionary) {
        for (int i = dictionary.length - 1; i >= 0; i--) {
            value = value.replaceAll("(?U)\\b" + dictionary[i] + "\\b", Integer.toString(i));
        }
        return value;
    }

    static String optionKey(String value) {
        return Arrays.stream(vietnameseTime(value).split(" ")).filter(word -> !CONNECTORS.contains(word))
                .sorted().collect(Collectors.joining(" "));
    }

    static boolean answerContainsFact(String answer, String fact) {
        String text = " " + vietnameseTime(answer) + " ";
        String phrase = " " + vietnameseTime(fact) + " ";
        for (int from = 0, at; (at = text.indexOf(phrase, from)) >= 0; from = at + 1) {
            if (!NEGATION.matcher(text.substring(0, at).stripTrailing()).find()) return true;
        }
        return false;
    }

    static boolean containsPhrase(String text, String phrase) {
        return (" " + words(text) + " ").contains(" " + words(phrase) + " ");
    }

    static boolean copiesSpeech(String text, String spoken) {
        String[] tokens = words(text).split(" ");
        for (int i = 0; i + 4 <= tokens.length; i++) {
            if (containsPhrase(spoken, String.join(" ", Arrays.copyOfRange(tokens, i, i + 4)))) return true;
        }
        return false;
    }

    static String words(String value) {
        return lower(value).replaceAll("[^\\p{L}\\p{M}\\p{N}]+", " ").strip();
    }

    private static String lower(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFC).toLowerCase(Locale.ROOT);
    }
}
