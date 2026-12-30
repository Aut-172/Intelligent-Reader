package reader.server.ai;

import jakarta.servlet.http.HttpServletRequest;
import java.util.UUID;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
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

    @GetMapping("/readiness")
    ResponseEntity<?> readiness(HttpServletRequest request,
            @RequestHeader(value = "X-Pilot-Operator-Secret", required = false) String secret) {
        if (!service.authorized(request.getRemoteAddr(), secret)) return denied();
        var gate = service.readiness();
        return response(gate.previewAvailable() ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE, gate);
    }

    @PostMapping("/preview")
    ResponseEntity<?> preview(HttpServletRequest request,
            @RequestHeader(value = "X-Pilot-Operator-Secret", required = false) String secret) {
        if (!service.authorized(request.getRemoteAddr(), secret)) return denied();
        var outcome = service.preview();
        var preview = outcome.preview();
        if (preview == null) return response(HttpStatus.SERVICE_UNAVAILABLE, outcome.gate());
        return response(HttpStatus.OK, new Preview(preview.attemptId(), preview.request(),
                preview.config().releaseReference(), preview.config().tokenRuleReference()));
    }

    @PostMapping(path = "/run", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> run(HttpServletRequest request,
            @RequestHeader(value = "X-Pilot-Operator-Secret", required = false) String secret,
            @RequestBody Confirmation confirmation) {
        if (!service.authorized(request.getRemoteAddr(), secret)) return denied();
        return response(HttpStatus.OK, service.run(confirmation.attemptId(), confirmation.acknowledgement()));
    }

    private static ResponseEntity<?> denied() {
        return response(HttpStatus.FORBIDDEN, new PilotAdminService.Gate("PILOT_CLOSED", null));
    }

    private static ResponseEntity<?> response(HttpStatus status, Object body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    record Confirmation(UUID attemptId, String acknowledgement) { }
    record Preview(UUID attemptId, SyntheticPilot.Request request, String releaseReference, String tokenRuleReference) { }
}
