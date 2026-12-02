package com.buxby.buxby_backend.alarm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDateTime;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

class AlarmPostponeControllerTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 3, 6, 10);
    private static final LocalDateTime WAKE = LocalDateTime.of(2026, 12, 3, 6, 28);
    private static final LocalDateTime LEAVE = LocalDateTime.of(2026, 12, 3, 7, 0);

    private static AlarmReservation alarm() {
        AlarmReservation alarm = new AlarmReservation("1", "학교",
                LocalDateTime.of(2026, 12, 3, 8, 0), WAKE, LEAVE, 40, 30);
        alarm.status = "SCHEDULED";
        return alarm;
    }

    private static int status(Throwable e) {
        return ((ResponseStatusException) e).getStatusCode().value();
    }

    @Test
    void postponesFromOriginalTimes() {
        AlarmReservation alarm = alarm();

        assertThat(AlarmPostponeController.apply(alarm, 11, WAKE, "BUS_DELAY 160번", NOW)).isTrue();
        assertThat(alarm.wakeTime).isEqualTo(WAKE.plusMinutes(11));
        assertThat(alarm.leaveHomeTime).isEqualTo(LEAVE.plusMinutes(11));
        assertThat(alarm.originalWakeTime).isEqualTo(WAKE);
        assertThat(alarm.originalLeaveHomeTime).isEqualTo(LEAVE);
        assertThat(alarm.postponedMinutes).isEqualTo(11);
        assertThat(alarm.postponeReason).isEqualTo("BUS_DELAY 160번");
        assertThat(alarm.status).isEqualTo("PENDING_CLIENT");

        // 누적이 아니라 원래 시각 기준
        assertThat(AlarmPostponeController.apply(alarm, 5, WAKE.plusMinutes(11), null, NOW)).isTrue();
        assertThat(alarm.wakeTime).isEqualTo(WAKE.plusMinutes(5));
        assertThat(alarm.originalWakeTime).isEqualTo(WAKE);
    }

    @Test
    void sameMinutesIsNoOp() {
        AlarmReservation alarm = alarm();
        AlarmPostponeController.apply(alarm, 10, WAKE, null, NOW);
        alarm.status = "SCHEDULED";

        assertThat(AlarmPostponeController.apply(alarm, 10, WAKE.plusMinutes(10), null, NOW)).isFalse();
        assertThat(alarm.status).isEqualTo("SCHEDULED");
        assertThat(alarm.wakeTime).isEqualTo(WAKE.plusMinutes(10));
    }

    @Test
    void zeroRevertsToOriginal() {
        AlarmReservation alarm = alarm();
        AlarmPostponeController.apply(alarm, 10, WAKE, null, NOW);

        assertThat(AlarmPostponeController.apply(alarm, 0, WAKE.plusMinutes(10), null, NOW)).isTrue();
        assertThat(alarm.wakeTime).isEqualTo(WAKE);
        assertThat(alarm.leaveHomeTime).isEqualTo(LEAVE);
        assertThat(alarm.originalWakeTime).isNull();
        assertThat(alarm.postponedMinutes).isNull();
        assertThat(alarm.postponeReason).isNull();
    }

    @Test
    void rejectsStaleWakeTime() {
        assertThatThrownBy(() -> AlarmPostponeController.apply(alarm(), 10, WAKE.minusMinutes(5), null, NOW))
                .satisfies(e -> assertThat(status(e)).isEqualTo(409));
    }

    @Test
    void rejectsAfterWakeTimePassed() {
        assertThatThrownBy(() -> AlarmPostponeController.apply(alarm(), 10, WAKE, null, WAKE.plusMinutes(1)))
                .satisfies(e -> assertThat(status(e)).isEqualTo(409));
    }

    @Test
    void rejectsRevertIntoThePast() {
        AlarmReservation alarm = alarm();
        AlarmPostponeController.apply(alarm, 10, WAKE, null, NOW);

        // 6:30: 미룬 기상(6:38)은 아직이지만 원래 기상(6:28)은 지났다
        assertThatThrownBy(() -> AlarmPostponeController.apply(alarm, 0, WAKE.plusMinutes(10), null,
                WAKE.plusMinutes(2)))
                .satisfies(e -> assertThat(status(e)).isEqualTo(409));
        assertThat(alarm.wakeTime).isEqualTo(WAKE.plusMinutes(10));
    }

    @Test
    void rejectsCancelledAndOutOfRange() {
        AlarmReservation cancelled = alarm();
        cancelled.status = "CANCELLED";
        assertThatThrownBy(() -> AlarmPostponeController.apply(cancelled, 10, WAKE, null, NOW))
                .satisfies(e -> assertThat(status(e)).isEqualTo(409));
        assertThatThrownBy(() -> AlarmPostponeController.apply(alarm(), 31, WAKE, null, NOW))
                .satisfies(e -> assertThat(status(e)).isEqualTo(400));
    }

    @Test
    void rejectsLeavingAfterDesiredArrival() {
        AlarmReservation alarm = new AlarmReservation("1", "학교",
                LEAVE.plusMinutes(5), WAKE, LEAVE, 4, 30);
        assertThatThrownBy(() -> AlarmPostponeController.apply(alarm, 10, WAKE, null, NOW))
                .satisfies(e -> assertThat(status(e)).isEqualTo(400));
    }
}
