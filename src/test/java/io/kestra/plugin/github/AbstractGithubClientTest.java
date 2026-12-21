package io.kestra.plugin.github;

import io.kestra.core.junit.annotations.KestraTest;
import io.micronaut.context.ApplicationContext;
import io.micronaut.runtime.server.EmbeddedServer;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.TestInstance;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@KestraTest
public abstract class AbstractGithubClientTest {
    @Inject
    protected EmbeddedServer embeddedServer;

    @Inject
    protected ApplicationContext applicationContext;

    @BeforeAll
    void startServer() {
        embeddedServer = applicationContext.getBean(EmbeddedServer.class);
        embeddedServer.start();
    }

    @AfterAll
    void stopServer() {
        if (embeddedServer != null) {
            embeddedServer.stop();
        }
    }

    @BeforeEach
    void reset() {
        MockController.data = null;
        MockController.headers.clear();
        MockController.queryParameters.clear();
        MockController.runConclusion = "success";
        MockController.runUpdatedAt = "2024-01-01T00:05:00Z";
        MockController.runStatus = "completed";
        MockController.runCancelled = false;
        MockController.dispatchReturnsRunDetails = true;
        MockController.dispatchFails = false;
        MockController.runNotFoundResponses.set(0);
        MockController.runNotFoundAfterFirstLookup.set(0);
        MockController.runLookups.set(0);
        MockController.archiveMissing = false;
        MockController.archiveRedirect = null;
        MockController.archiveRenamed = false;
        MockController.archiveRateLimited = false;
        MockController.renamedAuthorization = null;
        MockController.lastPath = null;
    }
}
