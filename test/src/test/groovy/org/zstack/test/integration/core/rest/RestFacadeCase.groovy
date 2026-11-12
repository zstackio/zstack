package org.zstack.test.integration.core.rest

import org.springframework.http.HttpEntity
import org.zstack.core.rest.RESTFacadeImpl
import org.zstack.header.console.ConsoleConstants
import org.zstack.header.errorcode.ErrorCode
import org.zstack.header.errorcode.SysErrors
import org.zstack.header.rest.AsyncRESTCallback
import org.zstack.header.rest.RESTFacade
import org.zstack.portal.managementnode.ManagementNodeManagerImpl
import org.zstack.test.core.rest.RESTBeanForTest
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase
import org.zstack.testlib.WebBeanConstructor
import org.zstack.utils.URLBuilder

import java.util.concurrent.TimeUnit
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException

class RestFacadeCase extends SubCase {
    EnvSpec env
    String BASE_URL = "/test-rest-facade"

    @Override
    void clean() {
        env.delete()
    }

    @Override
    void setup() {
        useSpring(ZStackTest.springSpec)
    }

    @Override
    void environment() {
        env = env {

        }
    }

    @Override
    void test() {
        env.create {
            testRestFacadeFailureWillBeRecorded()
            testManagementNodeWaitsForCallback()
        }
    }

    void testManagementNodeWaitsForCallback() {
        def node = new ManagementNodeManagerImpl()
        def callbacks = new ArrayBlockingQueue<AsyncRESTCallback>(1)
        RESTFacade restf = [
                getCallbackUrl: { "http://127.0.0.1/callback" },
                asyncJsonPost: { String url, String body, Map headers, AsyncRESTCallback callback, TimeUnit unit, long timeout ->
                    callbacks.add(callback)
                }
        ] as RESTFacade
        def executor = Executors.newSingleThreadExecutor()
        try {
            def startup = executor.submit({ node.waitForHttpCallback(restf, 10000L) } as Runnable)
            def callback = callbacks.poll(5, TimeUnit.SECONDS)
            assert callback != null: "MN startup must probe the callback endpoint"
            try {
                startup.get(100, TimeUnit.MILLISECONDS)
                assert false: "MN startup must wait until the callback succeeds"
            } catch (TimeoutException ignored) {
            }
            callback.success(new HttpEntity<String>("{}"))
            startup.get(5, TimeUnit.SECONDS)
        } finally {
            node.isRunning = false
            executor.shutdownNow()
        }
    }

    void testRestFacadeFailureWillBeRecorded() {
        RESTFacadeImpl restf = bean(RESTFacadeImpl.class)

        String requestContent = "test"
        boolean hangUntilTimeout = true
        env.simulator(BASE_URL) { HttpEntity<String> e ->
            while (hangUntilTimeout) {
                sleep(100)
            }

            assert e.body == requestContent
            return e.toString()
        }

        boolean timeout = false
        boolean success = false
        String url = URLBuilder.buildHttpUrl("127.0.0.1", WebBeanConstructor.port, BASE_URL)
        restf.asyncJsonPost(url, requestContent, new AsyncRESTCallback(null) {
            @Override
            void fail(ErrorCode err) {
                timeout = err.isError(SysErrors.TIMEOUT)
            }

            @Override
            void success(HttpEntity<String> responseEntity) {
                success = true
            }
        }, TimeUnit.MILLISECONDS, 200)

        retryInSecs {
            assert timeout
            assert !success
        }

        hangUntilTimeout = false
        retryInSecs {
            assert restf.notifiedFailureHttpTasks.size() == 1
        }

        restf.notifiedFailureHttpTasks.clear()
    }
}
