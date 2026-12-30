package reader.server.ai;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/pilot")
final class PilotAdminController {
    private final PilotAdminService service;

    PilotAdminController(PilotAdminService service) {
        this.service = service;
    }

    @PostMapping("/preview")
    ResponseEntity<?> preview(HttpServletRequest request,
            @RequestHeader(value = "X-Pilot-Operator-Secret", required = false) String secret) {
        if (!service.authorized(request.getRemoteAddr(), secret)) return denied();
        var preview = service.preview();
        if (preview == null) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new Gate("PILOT_NOT_READY", service.budget().gate().name()));
        return ResponseEntity.ok(new Preview(preview.attemptId(), preview.request(),
                preview.config().releaseReference(), preview.config().tokenRuleReference()));
    }

    @PostMapping(path = "/run", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> run(HttpServletRequest request,
            @RequestHeader(value = "X-Pilot-Operator-Secret", required = false) String secret,
            @RequestBody Confirmation confirmation) {
        if (!service.authorized(request.getRemoteAddr(), secret)) return denied();
        return ResponseEntity.ok(service.run(confirmation.attemptId(), confirmation.acknowledgement()));
    }

    private static ResponseEntity<Gate> denied() {
        return ResponseEntity.status(HttpStatus.FORBIDDEN).body(new Gate("PILOT_CLOSED", null));
    }

    record Confirmation(UUID attemptId, String acknowledgement) { }
    record Preview(UUID attemptId, SyntheticPilot.Request request, String releaseReference, String tokenRuleReference) { }
    record Gate(String code, String budgetGate) { }
}
