package com.firstclub.platform.secrets;

import com.firstclub.platform.secrets.entity.CredentialVersion;
import com.firstclub.platform.secrets.entity.CredentialVersion.CredentialStatus;
import com.firstclub.platform.secrets.repository.CredentialVersionRepository;
import com.firstclub.platform.secrets.service.impl.CredentialRotationServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("CredentialRotationService Unit Tests")
class CredentialRotationServiceTest {

    @Mock private CredentialVersionRepository repository;

    private SimpleMeterRegistry meterRegistry;
    private CredentialRotationServiceImpl service;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        service = new CredentialRotationServiceImpl(repository, meterRegistry);
        ReflectionTestUtils.invokeMethod(service, "init");
    }

    // ─── prepare() ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("prepare()")
    class Prepare {

        @Test
        @DisplayName("creates NEXT version with incremented version number")
        void createsNextVersion() {
            when(repository.existsByCredentialNameAndStatus("webhook.secret", CredentialStatus.NEXT))
                    .thenReturn(false);
            when(repository.findMaxVersionByName("webhook.secret")).thenReturn(2);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            CredentialVersion result = service.prepare("webhook.secret", "new-key-material", "scheduled rotation");

            assertThat(result.getVersion()).isEqualTo(3);
            assertThat(result.getStatus()).isEqualTo(CredentialStatus.NEXT);
            assertThat(result.getKeyMaterial()).isEqualTo("new-key-material");
            assertThat(result.getNotes()).isEqualTo("scheduled rotation");
            assertThat(meterRegistry.counter("secrets.rotation.prepare.total").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("assigns version 1 when no prior versions exist")
        void firstVersionIsOne() {
            when(repository.existsByCredentialNameAndStatus(anyString(), any())).thenReturn(false);
            when(repository.findMaxVersionByName("jwt.key")).thenReturn(0);
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            CredentialVersion result = service.prepare("jwt.key", "secret", null);

            assertThat(result.getVersion()).isEqualTo(1);
        }

        @Test
        @DisplayName("throws when a NEXT version already exists")
        void throwsWhenNextAlreadyExists() {
            when(repository.existsByCredentialNameAndStatus("webhook.secret", CredentialStatus.NEXT))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.prepare("webhook.secret", "key", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("NEXT version already exists");
        }

        @Test
        @DisplayName("does not call findMaxVersion when NEXT already exists")
        void doesNotIncrementWhenBlocked() {
            when(repository.existsByCredentialNameAndStatus(anyString(), eq(CredentialStatus.NEXT)))
                    .thenReturn(true);

            assertThatThrownBy(() -> service.prepare("name", "key", null))
                    .isInstanceOf(IllegalStateException.class);

            verify(repository, never()).findMaxVersionByName(anyString());
        }
    }

    // ─── promote() ───────────────────────────────────────────────────────────

    @Nested
    @DisplayName("promote()")
    class Promote {

        @Test
        @DisplayName("promotes NEXT to ACTIVE and retires existing ACTIVE")
        void promotesAndRetires() {
            CredentialVersion nextVersion = nextVersion(3);
            CredentialVersion activeVersion = activeVersion(2);

            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.NEXT))
                    .thenReturn(Optional.of(nextVersion));
            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.ACTIVE))
                    .thenReturn(Optional.of(activeVersion));
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            CredentialVersion result = service.promote("webhook.secret");

            assertThat(result.getStatus()).isEqualTo(CredentialStatus.ACTIVE);
            assertThat(result.getActivatedAt()).isNotNull();
            assertThat(activeVersion.getStatus()).isEqualTo(CredentialStatus.RETIRED);
            assertThat(activeVersion.getRetiredAt()).isNotNull();
            assertThat(meterRegistry.counter("secrets.rotation.promote.total").count()).isEqualTo(1.0);
        }

        @Test
        @DisplayName("promotes NEXT to ACTIVE with no retirement when no ACTIVE exists")
        void promotesWithNoExistingActive() {
            CredentialVersion nextVersion = nextVersion(1);

            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.NEXT))
                    .thenReturn(Optional.of(nextVersion));
            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.ACTIVE))
                    .thenReturn(Optional.empty());
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            CredentialVersion result = service.promote("webhook.secret");

            assertThat(result.getStatus()).isEqualTo(CredentialStatus.ACTIVE);
            // save called once for the promoted version only
            verify(repository, times(1)).save(any());
        }

        @Test
        @DisplayName("throws when no NEXT version exists")
        void throwsWhenNoNextVersion() {
            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.NEXT))
                    .thenReturn(Optional.empty());

            assertThatThrownBy(() -> service.promote("webhook.secret"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("No NEXT version found");
        }

        @Test
        @DisplayName("promoted version has activatedAt timestamp set")
        void activatedAtIsSet() {
            CredentialVersion nextVersion = nextVersion(2);
            when(repository.findByCredentialNameAndStatus(anyString(), eq(CredentialStatus.NEXT)))
                    .thenReturn(Optional.of(nextVersion));
            when(repository.findByCredentialNameAndStatus(anyString(), eq(CredentialStatus.ACTIVE)))
                    .thenReturn(Optional.empty());
            when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

            service.promote("jwt.key");

            assertThat(nextVersion.getActivatedAt()).isNotNull();
        }
    }

    // ─── currentActive() ─────────────────────────────────────────────────────

    @Nested
    @DisplayName("currentActive()")
    class CurrentActive {

        @Test
        @DisplayName("returns ACTIVE version when present")
        void returnsActiveVersion() {
            CredentialVersion active = activeVersion(1);
            when(repository.findByCredentialNameAndStatus("webhook.secret", CredentialStatus.ACTIVE))
                    .thenReturn(Optional.of(active));

            assertThat(service.currentActive("webhook.secret")).contains(active);
        }

        @Test
        @DisplayName("returns empty when no ACTIVE version")
        void returnsEmptyWhenNone() {
            when(repository.findByCredentialNameAndStatus(anyString(), eq(CredentialStatus.ACTIVE)))
                    .thenReturn(Optional.empty());

            assertThat(service.currentActive("webhook.secret")).isEmpty();
        }
    }

    // ─── listVersions() ──────────────────────────────────────────────────────

    @Nested
    @DisplayName("listVersions()")
    class ListVersions {

        @Test
        @DisplayName("returns all versions newest first")
        void returnsAllVersions() {
            List<CredentialVersion> versions = List.of(nextVersion(3), activeVersion(2));
            when(repository.findByCredentialNameOrderByVersionDesc("webhook.secret"))
                    .thenReturn(versions);

            assertThat(service.listVersions("webhook.secret")).isEqualTo(versions);
        }

        @Test
        @DisplayName("returns empty list when no versions exist")
        void returnsEmptyList() {
            when(repository.findByCredentialNameOrderByVersionDesc(anyString()))
                    .thenReturn(List.of());

            assertThat(service.listVersions("unknown")).isEmpty();
        }
    }

    // ─── helpers ─────────────────────────────────────────────────────────────

    private CredentialVersion nextVersion(int version) {
        CredentialVersion cv = new CredentialVersion();
        cv.setId((long) version);
        cv.setCredentialName("webhook.secret");
        cv.setVersion(version);
        cv.setKeyMaterial("key-v" + version);
        cv.setStatus(CredentialStatus.NEXT);
        return cv;
    }

    private CredentialVersion activeVersion(int version) {
        CredentialVersion cv = new CredentialVersion();
        cv.setId((long) version);
        cv.setCredentialName("webhook.secret");
        cv.setVersion(version);
        cv.setKeyMaterial("key-v" + version);
        cv.setStatus(CredentialStatus.ACTIVE);
        return cv;
    }
}
