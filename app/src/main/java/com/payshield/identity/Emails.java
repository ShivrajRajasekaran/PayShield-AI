package com.payshield.identity;

import java.util.Locale;

/** The single email canonical form, shared by registration and login lookups. */
final class Emails {
    private Emails() {}
    static String normalise(String email) { return email.trim().toLowerCase(Locale.ROOT); }
}
