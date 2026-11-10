package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.UnsatisfiedDependencyException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsBuildStateTransactionalEventTest {

    private AnnotationConfigApplicationContext context;
    private JenkinsBuildStateManager stateManager;
    private StubTransactionManager transactionManager;
    private static BuildRepository mockBuildRepository;
    private static TestEventListener mockEventListener;
    private static final AtomicBoolean simulatePublisherFailure = new AtomicBoolean(false);

    public interface TestEventListener {
        void onEvent(InternalBuildDomainEvent event);
    }

    @Component
    static class AfterCommitEventReceiver {
        private final TestEventListener listener;

        public AfterCommitEventReceiver(TestEventListener listener) {
            this.listener = listener;
        }

        @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
        public void handle(InternalBuildDomainEvent event) {
            listener.onEvent(event);
        }
    }

    static class StubTransactionManager extends AbstractPlatformTransactionManager {
        final AtomicInteger commitCount = new AtomicInteger(0);
        final AtomicInteger rollbackCount = new AtomicInteger(0);

        @Override
        protected Object doGetTransaction() throws TransactionException {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) throws TransactionException {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) throws TransactionException {
            commitCount.incrementAndGet();
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) throws TransactionException {
            rollbackCount.incrementAndGet();
        }
    }

    @Configuration
    @EnableTransactionManagement
    static class TestConfig {
        @Bean
        public StubTransactionManager transactionManager() {
            StubTransactionManager tm = new StubTransactionManager();
            tm.setTransactionSynchronization(AbstractPlatformTransactionManager.SYNCHRONIZATION_ALWAYS);
            return tm;
        }

        @Bean
        public BuildRepository buildRepository() {
            return mockBuildRepository;
        }

        @Bean
        public TestEventListener testEventListener() {
            return mockEventListener;
        }

        @Bean
        public AfterCommitEventReceiver afterCommitEventReceiver(TestEventListener testEventListener) {
            return new AfterCommitEventReceiver(testEventListener);
        }

        @Bean
        public JenkinsBuildStateManager jenkinsBuildStateManager(BuildRepository buildRepository,
                                                                 ApplicationEventPublisher eventPublisher) {
            // Wrap the application context's publisher with a fault-injectable proxy
            ApplicationEventPublisher injectablePublisher = event -> {
                if (simulatePublisherFailure.get()) {
                    throw new RuntimeException("Simulated publisher registration failure");
                }
                eventPublisher.publishEvent(event);
            };
            return new JenkinsBuildStateManager(buildRepository, injectablePublisher);
        }
    }

    private User testUser;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        simulatePublisherFailure.set(false);
        mockBuildRepository = mock(BuildRepository.class);
        mockEventListener = mock(TestEventListener.class);

        testUser = User.builder().id(55L).username("tenant-55").build();
        testBuild = Build.builder()
                .id(200L)
                .buildNumber(12)
                .user(testUser)
                .status(BuildStatus.TRIGGERING)
                .build();

        context = new AnnotationConfigApplicationContext(TestConfig.class);
        transactionManager = context.getBean(StubTransactionManager.class);
        stateManager = context.getBean(JenkinsBuildStateManager.class);
    }

    @AfterEach
    void tearDown() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    @DisplayName("Mandatory injection: Spring startup succeeds with valid publisher")
    void contextStartup_SucceedsWithMandatoryDependencies() {
        assertNotNull(context.getBean(JenkinsBuildStateManager.class));
    }

    @Test
    @DisplayName("recordTriggerSuccess: Commits REQUIRES_NEW transaction and delivers event to AFTER_COMMIT listener")
    void recordTriggerSuccess_CommitDeliversEvent() {
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.transitionTriggeringToQueued(eq(200L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), any(), any())).thenReturn(1);

        stateManager.recordTriggerSuccess(200L, "http://localhost:8081/queue/item/99/", 99L);

        // Transaction must have committed
        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(0, transactionManager.rollbackCount.get());

        // After successful commit of REQUIRES_NEW, AFTER_COMMIT listener receives exactly 1 event
        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(mockEventListener, times(1)).onEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(55L, event.getTrustedUserId());
        assertEquals(200L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("QUEUED", event.getData().get("status"));
        assertEquals(200L, event.getData().get("buildId"));
        assertEquals(55L, event.getData().get("tenantId"));
        assertNotNull(event.getData().get("timestamp"));
    }

    @Test
    @DisplayName("recordTriggerSuccess: Publisher exception triggers transaction rollback and suppresses event")
    void recordTriggerSuccess_PublisherFailure_RollsBackTransaction() {
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.transitionTriggeringToQueued(eq(200L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), any(), any())).thenReturn(1);

        simulatePublisherFailure.set(true);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                stateManager.recordTriggerSuccess(200L, "http://localhost:8081/queue/item/99/", 99L));
        assertEquals("Simulated publisher registration failure", ex.getMessage());

        // Transaction must have rolled back
        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());

        // AFTER_COMMIT listener must NEVER receive the event on rollback
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordTriggerSuccess: Database error triggers rollback and suppresses AFTER_COMMIT event delivery")
    void recordTriggerSuccess_DatabaseError_RollsBackTransaction() {
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.transitionTriggeringToQueued(eq(200L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), any(), any())).thenThrow(new RuntimeException("Database write failure"));

        assertThrows(RuntimeException.class, () ->
                stateManager.recordTriggerSuccess(200L, "http://localhost:8081/queue/item/99/", 99L));

        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordQueueExecutable: Commits REQUIRES_NEW transaction and delivers QUEUED -> BUILDING event")
    void recordQueueExecutable_CommitDeliversEvent() {
        testBuild.setStatus(BuildStatus.QUEUED);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        stateManager.recordQueueExecutable(200L, 88);

        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(0, transactionManager.rollbackCount.get());

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(mockEventListener, times(1)).onEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(55L, event.getTrustedUserId());
        assertEquals(200L, event.getBuildId());
        assertEquals("QUEUED", event.getData().get("previousStatus"));
        assertEquals("BUILDING", event.getData().get("status"));
    }

    @Test
    @DisplayName("recordQueueExecutable: Publisher exception triggers transaction rollback and suppresses event")
    void recordQueueExecutable_PublisherFailure_RollsBackTransaction() {
        testBuild.setStatus(BuildStatus.QUEUED);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        simulatePublisherFailure.set(true);

        RuntimeException ex = assertThrows(RuntimeException.class, () ->
                stateManager.recordQueueExecutable(200L, 88));
        assertEquals("Simulated publisher registration failure", ex.getMessage());

        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordQueueExecutable: Failed conditional state update (non-QUEUED) publishes no event")
    void recordQueueExecutable_FailedCondition_PublishesNoEvent() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordQueueExecutable(200L, 88);

        assertEquals(BuildStatus.BUILDING, result.getStatus());
        // Transaction committed the read-only inspection, but no save and no event
        verify(mockBuildRepository, never()).save(any());
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordTriggerFailure: Commits REQUIRES_NEW transaction and delivers TRIGGERING -> FAILED event")
    void recordTriggerFailure_CommitDeliversEvent() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        stateManager.recordTriggerFailure(200L, "Remote Jenkins 500 Internal Error");

        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(0, transactionManager.rollbackCount.get());

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(mockEventListener, times(1)).onEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(55L, event.getTrustedUserId());
        assertEquals(200L, event.getBuildId());
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("FAILED", event.getData().get("status"));
        assertEquals("Remote Jenkins 500 Internal Error", event.getData().get("diagnostic"));
    }

    @Test
    @DisplayName("recordTriggerFailure: Publisher failure triggers rollback and suppresses event")
    void recordTriggerFailure_PublisherFailure_RollsBackTransaction() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        simulatePublisherFailure.set(true);

        assertThrows(RuntimeException.class, () ->
                stateManager.recordTriggerFailure(200L, "Remote Jenkins 500"));

        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordTriggerUncertain: Commits REQUIRES_NEW transaction and delivers TRIGGERING -> UNCERTAIN event")
    void recordTriggerUncertain_CommitDeliversEvent() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        stateManager.recordTriggerUncertain(200L, "SocketTimeoutException reading response");

        assertEquals(1, transactionManager.commitCount.get());
        assertEquals(0, transactionManager.rollbackCount.get());

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(mockEventListener, times(1)).onEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(55L, event.getTrustedUserId());
        assertEquals(200L, event.getBuildId());
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("UNCERTAIN", event.getData().get("status"));
        assertEquals("SocketTimeoutException reading response", event.getData().get("diagnostic"));
    }

    @Test
    @DisplayName("recordTriggerUncertain: Publisher failure triggers rollback and suppresses event")
    void recordTriggerUncertain_PublisherFailure_RollsBackTransaction() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));
        when(mockBuildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        simulatePublisherFailure.set(true);

        assertThrows(RuntimeException.class, () ->
                stateManager.recordTriggerUncertain(200L, "SocketTimeoutException"));

        assertEquals(0, transactionManager.commitCount.get());
        assertEquals(1, transactionManager.rollbackCount.get());
        verify(mockEventListener, never()).onEvent(any());
    }

    @Test
    @DisplayName("recordQueueCancelled: Failed conditional state update (non-QUEUED) publishes no event")
    void recordQueueCancelled_FailedCondition_PublishesNoEvent() {
        testBuild.setStatus(BuildStatus.FAILED);
        when(mockBuildRepository.findById(200L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordQueueCancelled(200L);

        assertEquals(BuildStatus.FAILED, result.getStatus());
        verify(mockBuildRepository, never()).save(any());
        verify(mockEventListener, never()).onEvent(any());
    }
}
