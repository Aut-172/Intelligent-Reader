package reader.server.ai;

import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

public interface ModelAdapter {
    Map<String, Object> generate(EvidenceValidator.ValidatedQuery request);

    @Component
    final class DeterministicDemo implements ModelAdapter {
        @Override
        public Map<String, Object> generate(EvidenceValidator.ValidatedQuery request) {
            List<String> references = request.evidenceIds().stream().sorted().toList();
            return Map.of("schemaVersion", "1", "answer", "Demo only: verify evidence locally before use.",
                    "citationRefs", references, "modelProfileRef", "deterministic-demo-v1",
                    "promptVersion", "demo-v1");
        }
    }
}
