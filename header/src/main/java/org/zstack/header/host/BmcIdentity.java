package org.zstack.header.host;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Compares identity evidence only; it neither queries nor controls a BMC. */
public final class BmcIdentity {
    private static final Pattern GUID = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern GUID_LINE = Pattern.compile(
            "^[\\t ]*System GUID[\\t ]*:[\\t ]*([^\\r\\n]*)\\r?$",
            Pattern.CASE_INSENSITIVE | Pattern.MULTILINE);
    public static final String UNKNOWN = "unknown";

    private BmcIdentity() {
    }

    public enum Verification {
        VERIFIED, MISMATCH, UNKNOWN
    }

    public static String normalize(String value) {
        if (value == null || !GUID.matcher(value).matches()) {
            return UNKNOWN;
        }
        String normalized = value.toLowerCase(Locale.ROOT);
        if ("00000000-0000-0000-0000-000000000000".equals(normalized)
                || "ffffffff-ffff-ffff-ffff-ffffffffffff".equals(normalized)) {
            return UNKNOWN;
        }
        return normalized;
    }

    /** Accept exactly one labelled system GUID from a successful read-only query. */
    public static String parseGuidOutput(String output) {
        if (output == null) {
            return UNKNOWN;
        }
        Matcher matcher = GUID_LINE.matcher(output);
        if (!matcher.find()) {
            return UNKNOWN;
        }
        String guid = normalize(matcher.group(1).trim());
        return matcher.find() ? UNKNOWN : guid;
    }

    /**
     * The owner count must describe the inventory snapshot from which expected
     * was obtained. An incomplete or unavailable count must not be reported as one.
     */
    public static Verification verify(String expected, String observed, long ownerCount) {
        String local = normalize(expected);
        String remote = normalize(observed);
        if (ownerCount != 1 || UNKNOWN.equals(local) || UNKNOWN.equals(remote)) {
            return Verification.UNKNOWN;
        }
        return local.equals(remote) ? Verification.VERIFIED : Verification.MISMATCH;
    }
}
