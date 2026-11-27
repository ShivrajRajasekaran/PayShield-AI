package com.payshield.common.money;

import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.springframework.stereotype.Component;

/** Exposed to Thymeleaf as ${@fmt.inr(paise)} / ${@fmt.dateTime(instant)}. Display zone is IST; storage stays UTC. */
@Component("fmt")
public class MoneyFormatter {
    private static final ZoneId IST = ZoneId.of("Asia/Kolkata");
    private static final DateTimeFormatter DT = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'IST'", Locale.ENGLISH);

    public String inr(long paise) { return Money.formatInr(paise); }
    public String dateTime(Instant instant) { return instant == null ? "—" : DT.format(instant.atZone(IST)); }
}
