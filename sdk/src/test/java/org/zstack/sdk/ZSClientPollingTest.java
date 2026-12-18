package org.zstack.sdk;

import com.sun.net.httpserver.HttpServer;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class ZSClientPollingTest {
    @Test
    public void simulatorKeepsTomcatContext() throws Exception {
        checkPolling(true, "zstack", "[::1]");
    }

    @Test
    public void unitTestsKeepJettyRootContext() throws Exception {
        checkPolling(true, null, "localhost");
    }

    @Test
    public void regularDeploymentKeepsTomcatContext() throws Exception {
        checkPolling(false, "zstack", "127.0.0.2");
    }

    private void checkPolling(boolean unitTest, String context, String locationHost) throws Exception {
        String prefix = context == null ? "" : "/" + context;
        String job = prefix + "/v1/api-jobs/1234?token=a%2Fb";
        AtomicReference<String> poll = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(prefix + "/v1/instance-offerings", exchange -> {
            String location = "http://" + locationHost + ":1" + job;
            byte[] body = ("{\"location\":\"" + location + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(202, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/", exchange -> {
            poll.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.sendResponseHeaders(job.equals(exchange.getRequestURI().toString()) ? 200 : 404, -1);
            exchange.close();
        });
        server.start();
        String previous = System.setProperty("unitTestOn", Boolean.toString(unitTest));
        try {
            ZSConfig config = new ZSConfig.Builder().setHostname("127.0.0.1")
                    .setPort(server.getAddress().getPort()).setContextPath(context)
                    .setReadTimeout(5, TimeUnit.SECONDS).build();
            CreateInstanceOfferingAction action = new CreateInstanceOfferingAction();
            action.name = "test";
            action.cpuNum = 1;
            action.memorySize = 1073741824L;
            action.sessionId = "test-session";
            ApiResult result = ZSClient.callWithConfig(action, config);
            assertEquals("GET " + job, poll.get());
            assertNull(result.error);
        } finally {
            server.stop(0);
            if (previous == null) {
                System.clearProperty("unitTestOn");
            } else {
                System.setProperty("unitTestOn", previous);
            }
        }
    }
}
