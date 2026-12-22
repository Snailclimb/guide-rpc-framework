package github.javaguide.ai.order.orchestrator;

import java.util.regex.Pattern;

/** The local examples use five-digit order numbers. Never guess an ID from arbitrary prose. */
record OrderQuestion(String orderId, String error) {
    private static final Pattern BARE_ID = Pattern.compile("[0-9]{5}");
    private static final Pattern REFERENCE = Pattern.compile(
            "(?:订单(?:编号|号|ID)?|\\border(?:\\s*id)?)\\s*[:：#]?\\s*([0-9]{5})"
                    + "(?=$|[\\s，,。！!？?、\\p{IsHan}])", Pattern.CASE_INSENSITIVE);
    // Also catch lists such as “订单 10001 和 10002” without treating TRK-10002 as an order.
    private static final Pattern NUMBER = Pattern.compile("(?<![A-Za-z0-9_-])[0-9]{5}(?![A-Za-z0-9_-])");

    static OrderQuestion parse(String prompt) {
        String text = prompt == null ? "" : prompt.strip();
        if (BARE_ID.matcher(text).matches()) {
            return new OrderQuestion(text, null);
        }
        var reference = REFERENCE.matcher(text);
        if (!reference.find()) {
            return new OrderQuestion(null, "ORDER_ID_MISSING");
        }
        String expected = reference.group(1);
        while (reference.find()) {
            if (!expected.equals(reference.group(1))) {
                return new OrderQuestion(null, "ORDER_ID_AMBIGUOUS");
            }
        }
        var numbers = NUMBER.matcher(text);
        while (numbers.find()) {
            if (!expected.equals(numbers.group())) {
                return new OrderQuestion(null, "ORDER_ID_AMBIGUOUS");
            }
        }
        return new OrderQuestion(expected, null);
    }
}
