package com.buxby.buxby_backend.alarm;

import com.buxby.buxby_backend.auth.CurrentUserService;
import jakarta.transaction.Transactional;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 버스가 늦게 와서 기상·출발 알람을 미룬다 (알람 설정 '버스 따라 알람 자동 조정').
 * 기기(앱·웹)가 실시간 도착 정보로 지연을 판단해 이미 기기 알람을 미룬 뒤 서버 예약에 맞춘다.
 *
 * postponeMinutes는 '처음 예약한 시각'에서 몇 분 미룰지다 (누적이 아니다).
 * 같은 값을 다시 보내도 결과가 같고, 0을 보내면 원래 시각으로 되돌린다.
 * 서버 자동 점검(AlarmAutoCheckScheduler)은 앞당기기만 하고, 앞당기면 미룬 기록을 지운다.
 */
@RestController
@RequestMapping("/api/alarm-reservations")
public class AlarmPostponeController {
    static final int MAX_POSTPONE_MINUTES = 30;

    private final AlarmReservationRepository reservations;
    private final CurrentUserService currentUser;

    public AlarmPostponeController(AlarmReservationRepository reservations,
                                   CurrentUserService currentUser) {
        this.reservations = reservations;
        this.currentUser = currentUser;
    }

    /**
     * @param postponeMinutes  처음 예약한 기상 시각에서 미룰 분 (0이면 되돌리기)
     * @param expectedWakeTime 기기가 알고 있는 지금 서버 기상 시각. 다르면 409 (먼저 /api/alarm-sync로 맞춘다)
     * @param reason           미룬 이유 (예: BUS_DELAY 160번 12분). 선택
     */
    public record PostponeRequest(
            @NotNull @Min(0) @Max(MAX_POSTPONE_MINUTES) Integer postponeMinutes,
            @NotNull LocalDateTime expectedWakeTime,
            @Size(max = 100) String reason) {}

    @PostMapping("/{id}/postpone")
    @Transactional
    public Map<String, Object> postpone(@PathVariable Long id,
                                        @Valid @RequestBody PostponeRequest request,
                                        Authentication authentication) {
        String userId = currentUser.requireUserId(authentication);
        AlarmReservation alarm = reservations.findByIdAndUserId(id, userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "해당 사용자의 예약을 찾을 수 없습니다."));

        boolean changed = apply(alarm, request.postponeMinutes(), request.expectedWakeTime(),
                request.reason(), LocalDateTime.now());
        if (changed) reservations.save(alarm);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("reservationId", alarm.id);
        result.put("changed", changed);
        result.put("postponedMinutes", alarm.postponedMinutes == null ? 0 : alarm.postponedMinutes);
        result.put("wakeTime", alarm.wakeTime);
        result.put("leaveHomeTime", alarm.leaveHomeTime);
        result.put("originalWakeTime", alarm.originalWakeTime == null ? alarm.wakeTime : alarm.originalWakeTime);
        result.put("originalLeaveHomeTime",
                alarm.originalLeaveHomeTime == null ? alarm.leaveHomeTime : alarm.originalLeaveHomeTime);
        result.put("status", alarm.status);
        result.put("autoCheckStatus", alarm.autoCheckStatus);
        return result;
    }

    /**
     * 예약 시각을 원래 시각 + minutes로 바꾼다. 바뀌었으면 true.
     * 바꾼 뒤에는 PENDING_CLIENT가 되어, 요청한 기기는 ack로, 다른 기기는 /api/alarm-sync로 맞춘다.
     */
    static boolean apply(AlarmReservation alarm, int minutes, LocalDateTime expectedWakeTime,
                         String reason, LocalDateTime now) {
        if ("CANCELLED".equals(alarm.status) || "FAILED".equals(alarm.status)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "취소 또는 실패한 예약은 수정할 수 없습니다.");
        }
        if (minutes < 0 || minutes > MAX_POSTPONE_MINUTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "알람은 0~" + MAX_POSTPONE_MINUTES + "분까지 미룰 수 있습니다.");
        }
        if (!alarm.wakeTime.equals(expectedWakeTime)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "서버 알람시간이 변경됐습니다. 다시 동기화한 뒤 시도하세요.");
        }
        int current = alarm.postponedMinutes == null ? 0 : alarm.postponedMinutes;
        if (minutes == current) return false;
        if (!alarm.wakeTime.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "기상시간이 이미 지나 알람을 바꿀 수 없습니다.");
        }

        LocalDateTime originalWake = alarm.originalWakeTime == null ? alarm.wakeTime : alarm.originalWakeTime;
        LocalDateTime originalLeave =
                alarm.originalLeaveHomeTime == null ? alarm.leaveHomeTime : alarm.originalLeaveHomeTime;
        LocalDateTime newWake = originalWake.plusMinutes(minutes);
        LocalDateTime newLeave = originalLeave.plusMinutes(minutes);
        if (!newWake.isAfter(now)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                    "바꾼 기상시간이 이미 지났습니다. 알람을 바꾸지 않았습니다.");
        }
        if (!newLeave.isBefore(alarm.desiredArrivalTime)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "도착 희망 시각 이후로는 출발 시각을 미룰 수 없습니다.");
        }

        alarm.wakeTime = newWake;
        alarm.leaveHomeTime = newLeave;
        if (minutes == 0) {
            clearPostpone(alarm);
            alarm.autoCheckStatus = "POSTPONE_REVERTED_CLIENT_RESCHEDULE_REQUIRED";
        } else {
            alarm.originalWakeTime = originalWake;
            alarm.originalLeaveHomeTime = originalLeave;
            alarm.postponedMinutes = minutes;
            alarm.postponeReason = reason == null || reason.isBlank() ? "BUS_DELAY" : reason.trim();
            alarm.autoCheckStatus = "POSTPONED_CLIENT_RESCHEDULE_REQUIRED";
        }
        alarm.scheduleUpdatedAt = now;
        alarm.status = "PENDING_CLIENT";
        return true;
    }

    /** 미룬 기록만 지운다 (예약 시각은 호출한 쪽이 정한다) */
    static void clearPostpone(AlarmReservation alarm) {
        alarm.originalWakeTime = null;
        alarm.originalLeaveHomeTime = null;
        alarm.postponedMinutes = null;
        alarm.postponeReason = null;
    }
}
