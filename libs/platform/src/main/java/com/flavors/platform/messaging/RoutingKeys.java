package com.flavors.platform.messaging;

/** AMQP topic matching: words are separated by dots, {@code *} is one word, {@code #} is zero or more words. */
public final class RoutingKeys {

    private RoutingKeys() {
    }

    public static boolean matches(String pattern, String key) {
        return match(pattern.split("\\."), 0, key.split("\\."), 0);
    }

    private static boolean match(String[] pattern, int p, String[] key, int k) {
        if (p == pattern.length) {
            return k == key.length;
        }
        if (pattern[p].equals("#")) {
            for (int skip = k; skip <= key.length; skip++) {
                if (match(pattern, p + 1, key, skip)) {
                    return true;
                }
            }
            return false;
        }
        if (k == key.length) {
            return false;
        }
        return (pattern[p].equals("*") || pattern[p].equals(key[k])) && match(pattern, p + 1, key, k + 1);
    }
}
