package reader.server.identitysync;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice(basePackages = "reader.server.identitysync")
public class SyncErrors {
    @ExceptionHandler(SyncFailure.class)
    ResponseEntity<SyncContract.ErrorEnvelope> failed(SyncFailure failure, HttpServletRequest request) {
        return response(failure.code(), failure.status(), request);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class})
    ResponseEntity<SyncContract.ErrorEnvelope> invalidRequest(Exception exception, HttpServletRequest request) {
        return response("INVALID_REQUEST", HttpStatus.BAD_REQUEST, request);
    }

    static ResponseEntity<SyncContract.ErrorEnvelope> response(String code, HttpStatus status, HttpServletRequest request) {
        String correlation = request.getHeader("X-Correlation-Id");
        if (correlation == null || !correlation.matches("[A-Za-z0-9_-]{1,64}")) correlation = "unavailable";
        return ResponseEntity.status(status).body(new SyncContract.ErrorEnvelope(
                code, status.is4xxClientError() ? "CLIENT" : "SERVER", code, false, null, correlation, 1));
    }
}
