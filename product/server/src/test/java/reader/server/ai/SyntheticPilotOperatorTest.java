package reader.server.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Modifier;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.RestController;

class SyntheticPilotOperatorTest {
    @Test
    void requiresExplicitOfflineOptInAndApprovedSample() {
        assertThatThrownBy(() -> SyntheticPilotOperator.optIn(null)).isInstanceOf(IllegalArgumentException.class);
        var operator = SyntheticPilotOperator.optIn(SyntheticPilotOperator.Mode.OFFLINE_REHEARSAL);
        assertThatThrownBy(() -> operator.preview(null)).isInstanceOf(IllegalArgumentException.class);

        var preview = operator.preview(SyntheticPilot.Sample.LANTERN_TEST);
        assertThat(SyntheticPilot.isApprovedSample(preview.request())).isTrue();
        assertThat(preview.request().store()).isFalse();
        assertThat(preview.request().background()).isFalse();
        assertThat(preview.request().tools()).isEmpty();
        assertThat(SyntheticPilot.Preview.class.isAssignableFrom(preview.getClass())).isFalse();
        assertThat(Modifier.isPublic(SyntheticPilotOperator.class.getModifiers())).isFalse();
        assertThat(SyntheticPilotOperator.class.isAnnotationPresent(Component.class)).isFalse();
        assertThat(SyntheticPilotOperator.class.isAnnotationPresent(RestController.class)).isFalse();
    }

    @Test
    void rehearsesOnlyTheCurrentPreviewWithExactConfirmationAndAcknowledgement() {
        var operator = SyntheticPilotOperator.optIn(SyntheticPilotOperator.Mode.OFFLINE_REHEARSAL);
        var previous = operator.preview(SyntheticPilot.Sample.LANTERN_TEST);
        var current = operator.preview(SyntheticPilot.Sample.LANTERN_TEST);
        var another = SyntheticPilotOperator.optIn(SyntheticPilotOperator.Mode.OFFLINE_REHEARSAL)
                .preview(SyntheticPilot.Sample.LANTERN_TEST);

        assertThat(operator.rehearse(previous, previous.attemptId(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(another, another.attemptId(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(null, current.attemptId(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(current, UUID.randomUUID(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(current, current.attemptId(), null))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(current, current.attemptId(), "I authorize live calls"))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
        assertThat(operator.rehearse(current, current.attemptId(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.OFFLINE_REHEARSED);
        assertThat(operator.rehearse(current, current.attemptId(), SyntheticPilotOperator.ACKNOWLEDGEMENT))
                .isEqualTo(SyntheticPilotOperator.Decision.CONFIRMATION_REQUIRED);
    }

    @Test
    void rehearsalHasNoLiveDependenciesOrEndpoint() {
        assertThat(SyntheticPilotOperator.class.getDeclaredFields())
                .extracting(field -> field.getType().getName())
                .containsOnly(String.class.getName(), SyntheticPilotOperator.Preview.class.getName());
        assertThat(SyntheticPilotOperator.class.getDeclaredMethods())
                .noneMatch(method -> method.getName().equals("run") || method.getName().equals("send"));
    }
}
