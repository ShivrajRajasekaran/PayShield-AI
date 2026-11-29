package com.payshield.web;

import static com.payshield.payment.state.CustomerView.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.payment.state.CustomerView;
import com.payshield.web.TopupControls.Poll;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** Locks the view → controls table. A new CustomerView fails here until its row is decided deliberately. */
class TopupControlsTest {
    private static final Map<CustomerView, TopupControls> EXPECTED = Map.ofEntries(
        Map.entry(AWAITING_PAYMENT,    new TopupControls(false, false, Poll.OFF)),
        Map.entry(VERIFYING,           new TopupControls(true,  false, Poll.FAST)),   // message already says "Do not retry"
        Map.entry(PENDING,             new TopupControls(true,  true,  Poll.FAST)),
        Map.entry(PAID_CREDIT_PENDING, new TopupControls(true,  true,  Poll.FAST)),
        Map.entry(COMPLETED,           new TopupControls(false, false, Poll.OFF)),
        Map.entry(FAILED,              new TopupControls(false, false, Poll.OFF)),
        Map.entry(REVERSED,            new TopupControls(false, false, Poll.OFF)),
        Map.entry(REFUND_PENDING,      new TopupControls(false, true,  Poll.SLOW)),
        Map.entry(REFUNDED,            new TopupControls(false, false, Poll.OFF)),
        Map.entry(UNDER_REVIEW,        new TopupControls(false, false, Poll.SLOW)),   // escalated: status checks do nothing
        Map.entry(EXPIRED,             new TopupControls(false, false, Poll.OFF)));

    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void everyViewHasADeliberateRow(CustomerView view) {
        assertThat(EXPECTED).as("decide the controls for %s", view).containsKey(view);
        assertThat(TopupControls.of(view)).isEqualTo(EXPECTED.get(view));
    }

    /** Views polled without the banner rely on their own message to warn against paying twice. */
    @ParameterizedTest
    @EnumSource(CustomerView.class)
    void unresolvedViewsWithoutTheBannerSayDoNotPayInTheirMessage(CustomerView view) {
        var c = TopupControls.of(view);
        if (c.poll() != Poll.OFF && !c.hold()) assertThat(view.message).contains("Do not");
    }
}
