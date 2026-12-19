package com.lakeserl.mini_banking.ledger.api;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Objects;

/** Encodes and decodes opaque Base64URL keyset cursors {@code (bookingDate, journalNumber)}. */
public final class GlJournalCursorCodec {

	public record Cursor(LocalDate bookingDate, long journalNumber) {
		public Cursor {
			Objects.requireNonNull(bookingDate, "bookingDate must not be null");
			if (journalNumber <= 0) {
				throw new IllegalArgumentException("cursor journalNumber must be positive");
			}
		}
	}

	private GlJournalCursorCodec() {
	}

	public static String encode(LocalDate bookingDate, long journalNumber) {
		Objects.requireNonNull(bookingDate, "bookingDate must not be null");
		if (journalNumber <= 0) {
			throw new IllegalArgumentException("cursor journalNumber must be positive");
		}
		String raw = bookingDate + "|" + journalNumber;
		return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
	}

	public static Cursor decode(String cursor) {
		if (cursor == null || cursor.isBlank()) {
			throw new IllegalArgumentException("cursor must not be blank");
		}
		final String raw;
		try {
			raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("Malformed GL journal cursor encoding", e);
		}
		int sep = raw.indexOf('|');
		if (sep <= 0 || sep == raw.length() - 1 || raw.indexOf('|', sep + 1) >= 0) {
			throw new IllegalArgumentException("Malformed GL journal cursor payload");
		}
		try {
			LocalDate bookingDate = LocalDate.parse(raw.substring(0, sep));
			long journalNumber = Long.parseLong(raw.substring(sep + 1));
			return new Cursor(bookingDate, journalNumber);
		} catch (DateTimeParseException | NumberFormatException e) {
			throw new IllegalArgumentException("Malformed GL journal cursor values", e);
		}
	}
}
