package reader.server.ai;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.server.ResponseStatusException;

@RestControllerAdvice(basePackageClasses = AiQueryController.class)
public class AiErrors {
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, Object>> handle(ResponseStatusException exception) {
        String code = exception.getReason() == null ? exception.getStatusCode().value() == 413
                ? "PAYLOAD_TOO_LARGE" : "REQUEST_REJECTED" : exception.getReason();
        return ResponseEntity.status(exception.getStatusCode()).body(Map.of("error", Map.of("code", code)));
    }
}
