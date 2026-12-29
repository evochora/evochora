package org.evochora.node;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.net.ServerSocket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.awaitility.core.ConditionTimeoutException;
import org.evochora.junit.extensions.logging.AllowLog;
import org.evochora.junit.extensions.logging.LogLevel;
import org.evochora.junit.extensions.logging.LogWatchExtension;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.ExtendWith;

import com.typesafe.config.Config;
import com.typesafe.config.ConfigFactory;

import io.restassured.RestAssured;

@Tag("integration")
@DisplayName("Node End-to-End API Integration Test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@ExtendWith(LogWatchExtension.class)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@AllowLog(level = LogLevel.WARN, messagePattern = "Could not perform action on service.*")
class NodeIntegrationTest {

    private static final String BASE_PATH = "/pipeline/api";

    // @formatter:off
    private static final String TEST_CONFIG = """
            pipeline {
              startup {
                auto-start = false
                sequence = ["test-producer", "test-consumer"]
                excluded-resources = []
              }

              resources {
                test-queue {
                  class-name = "org.evochora.datapipeline.resources.queues.InMemoryBlockingQueue"
                  settings { capacity = 10, metrics-window-seconds = 30, coalescing-delay-ms = 0, disable-timestamps = false, estimated-bytes-per-item = 0 }
                }
                test-consumer-dlq {
                  class-name = "org.evochora.datapipeline.resources.queues.NullDeadLetterQueue"
                  settings {}
                }
                test-idempotency-tracker {
                  class-name = "org.evochora.datapipeline.resources.idempotency.InMemoryIdempotencyTracker"
                  settings { maxKeys = 1000, initialCapacity = 1000 }
                }
              }

              services {
                test-consumer {
                  class-name = "org.evochora.datapipeline.services.DummyConsumerService"
                  settings { max-messages = -1, processing-delay-ms = 0, log-received-messages = false, metrics-window-seconds = 30, max-retries = 3, shutdown-timeout = 5 }
                  resources {
                    input { resource = test-queue }
                    idempotency-tracker { resource = test-idempotency-tracker }
                    dlq { resource = test-consumer-dlq }
                  }
                }
                test-producer {
                  class-name = "org.evochora.datapipeline.services.DummyProducerService"
                  resources { output { resource = test-queue } }
                  settings { interval-ms = 1000, max-messages = -1, message-prefix = "Message", metrics-window-seconds = 30, shutdown-timeout = 5 }
                }
              }
            }

            node {
              startup-sequence = [pipeline, httpServer]
              processes {
                pipeline {
                  class-name = "org.evochora.node.processes.pipeline.ServiceManagerProcess"
                  settings = ${pipeline}
                }
                httpServer {
                  class-name = "org.evochora.node.processes.http.HttpServerProcess"
                  require = { service-manager = "pipeline" }
                  settings {
                    network {
                      host = "127.0.0.1"
                      port = %d
                      thread-pool { min-threads = 8, max-threads = 20, idle-timeout-ms = 60000 }
                    }
                    resource-bindings {}
                    static-files {}
                    controllers.pipeline {
                      class-name = "org.evochora.node.processes.http.api.pipeline.PipelineController"
                      path = "/pipeline/api"
                      settings {}
                    }
                  }
                }
              }
            }

            logging { level = "INFO" }
            """;
    // @formatter:on

    private Node testNode;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @BeforeAll
    void startNode() throws IOException {
        final int port = freePort();
        RestAssured.baseURI = "http://127.0.0.1";
        RestAssured.port = port;

        final Config testConfig = ConfigFactory.parseString(TEST_CONFIG.formatted(port)).resolve();
        testNode = new Node(testConfig.getConfig("node"));

        executor.submit(testNode::start);

        await().atMost(30, TimeUnit.SECONDS).until(() -> {
            try {
                // The status is read through a JSON path although only the answer counts here. The
                // first JSON path a JVM evaluates compiles Groovy, which takes the better part of a
                // second on an idle machine and more under load; paid here, it stays out of the
                // five-second wait after each /stop.
                given().when().get(BASE_PATH + "/status").then().statusCode(200).extract().path("status");
                return true;
            } catch (final Exception e) {
                return false;
            }
        });
    }

    /**
     * A port the operating system reports as free right now. Binding a fixed port would fail
     * whenever another process, such as a running node, already holds it.
     */
    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    @AfterAll
    void stopNode() {
        if (testNode != null) {
            testNode.stop();
        }
        executor.shutdownNow();
    }

    @BeforeEach
    void resetServicesToStopped() {
        // This ensures each test starts from a clean, predictable state.
        given().post(BASE_PATH + "/stop").then().statusCode(202);
        // The stop runs on the request thread, so every service has already been stopped when the
        // 202 arrives and the first poll should see STOPPED. The status is named in the failure,
        // because which one it stopped at is the whole answer: RUNNING means the stop is still
        // under way, while ERROR means a service thread survived its interrupt and the status will
        // never become STOPPED, however long this waits.
        try {
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                final String status = given().get(BASE_PATH + "/status")
                    .then().extract().path("status");
                assertThat("pipeline status after /stop", status, equalTo("STOPPED"));
            });
        } catch (final ConditionTimeoutException e) {
            throw new AssertionError(e.getMessage() + System.lineSeparator() + threadDump(), e);
        }
    }

    /**
     * Every thread with its full stack and the monitor it holds or waits for.
     *
     * <p>The wait above can run out for two reasons that its own message cannot tell apart. Either
     * the status kept coming back as something other than STOPPED, which the message then names,
     * or a status request never returned at all, in which case the assertion is never reached and
     * the message carries no status. Only the stacks say which thread is stuck and on what.
     *
     * @return a printable dump of all live threads.
     */
    private static String threadDump() {
        final StringBuilder dump = new StringBuilder("Thread dump:");
        for (final ThreadInfo info : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) {
            dump.append(System.lineSeparator())
                .append('"').append(info.getThreadName()).append("\" ").append(info.getThreadState());
            if (info.getLockName() != null) {
                dump.append(" on ").append(info.getLockName());
            }
            if (info.getLockOwnerName() != null) {
                dump.append(" owned by \"").append(info.getLockOwnerName()).append('"');
            }
            for (final StackTraceElement frame : info.getStackTrace()) {
                dump.append(System.lineSeparator()).append("\tat ").append(frame);
            }
        }
        return dump.toString();
    }

    @Test
    @Order(1)
    @DisplayName("GET /status - should initially return STOPPED status with two services")
    void getStatus_initially_returnsStopped() {
        given()
            .when()
                .get(BASE_PATH + "/status")
            .then()
                .statusCode(200)
                .body("status", equalTo("STOPPED"))
                .body("services", hasSize(2));
    }

    @Test
    @Order(2)
    @DisplayName("POST /start and /stop - should correctly change the pipeline state")
    void postStartAndStop_changesState() {
        // Start all services
        given().post(BASE_PATH + "/start").then().statusCode(202);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            given().get(BASE_PATH + "/status").then().body("status", equalTo("RUNNING"))
        );

        // Stop all services
        given().post(BASE_PATH + "/stop").then().statusCode(202);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            given().get(BASE_PATH + "/status").then().body("status", equalTo("STOPPED"))
        );
    }

    @Test
    @Order(3)
    @DisplayName("POST /service/{name}/start - should start one service and result in RUNNING status")
    void postStartSingleService_resultsInRunningStatus() {
        // Start only the consumer
        given().post(BASE_PATH + "/service/test-consumer/start").then().statusCode(202);

        // Verify the status - with new health-based logic, node is RUNNING
        // because both services are healthy (one RUNNING, one STOPPED but healthy)
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            given()
                .when().get(BASE_PATH + "/status")
                .then()
                    .statusCode(200)
                    .body("status", equalTo("RUNNING"))
                    .body("services.find { it.name == 'test-consumer' }.state", equalTo("RUNNING"))
                    .body("services.find { it.name == 'test-producer' }.state", equalTo("STOPPED"))
                    .body("services.find { it.name == 'test-consumer' }.healthy", equalTo(true))
                    .body("services.find { it.name == 'test-producer' }.healthy", equalTo(true))
        );
    }

    @Test
    @Order(4)
    @AllowLog(level = LogLevel.WARN, messagePattern = "Not found handler triggered.*")
    @DisplayName("GET /service/{name}/status - should return 404 for a non-existent service")
    void getStatusForNonExistentService_returns404() {
        given()
            .when()
                .get(BASE_PATH + "/service/non-existent-service/status")
            .then()
                .statusCode(404)
                .body("error", equalTo("Not Found"))
                .body("message", equalTo("Service not found: non-existent-service"));
    }

    @Test
    @Order(5)
    @AllowLog(level = LogLevel.WARN, messagePattern = "Invalid state transition for request.*")
    @DisplayName("POST /service/{name}/start - should return 409 when starting an already running service")
    void postStartOnRunningService_returns409() {
        // Start the service
        given().post(BASE_PATH + "/service/test-consumer/start").then().statusCode(202);
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
            given().get(BASE_PATH + "/service/test-consumer/status").then().body("state", equalTo("RUNNING"))
        );

        // Try to start it again
        given()
            .when()
                .post(BASE_PATH + "/service/test-consumer/start")
            .then()
                .statusCode(409) // Conflict
                .body("error", equalTo("Conflict"))
                .body("message", containsString("Service 'test-consumer' is already running"))
                .body("message", containsString("Use restartService() for an explicit restart."));
    }
}