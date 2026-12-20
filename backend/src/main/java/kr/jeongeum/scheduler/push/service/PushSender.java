package kr.jeongeum.scheduler.push.service;

import java.time.Duration;
import kr.jeongeum.scheduler.push.domain.PushDelivery;

public interface PushSender {
    boolean enabled();
    /** Check after preparing the request and immediately before handing it to the transport. */
    Result send(PushDelivery delivery, java.util.function.BooleanSupplier stillAuthorized);
    record Result(int status,String errorCode,Duration retryAfter) {
        public static Result canceled() { return new Result(-1, "DELIVERY_NO_LONGER_VALID", null); }
        public static Result response(int status,Duration retryAfter) { return new Result(status,"HTTP_"+status,retryAfter); }
        public static Result transientFailure(String code) { return new Result(0,code,null); }
    }
}
