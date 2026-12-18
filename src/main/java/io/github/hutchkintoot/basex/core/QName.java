package io.github.hutchkintoot.basex.core;

/** An expanded name: namespace URI ("" for none) and local name. */
public record QName(String uri, String local) {

    /** The name of a {@code Q{uri}local} EQName, or null if the text is not one. */
    public static QName parseEQName(String text) {
        if (!text.startsWith("Q{")) return null;
        int close = text.indexOf('}');
        if (close < 0) return null;
        return new QName(text.substring(2, close).strip(), text.substring(close + 1));
    }

    @Override
    public String toString() {
        return "Q{" + uri + "}" + local;
    }
}
