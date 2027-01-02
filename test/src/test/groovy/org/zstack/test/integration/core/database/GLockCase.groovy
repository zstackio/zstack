package org.zstack.test.integration.core.database

import com.mchange.v2.c3p0.ComboPooledDataSource
import org.zstack.core.db.DatabaseFacade
import org.zstack.core.db.GLock
import org.zstack.header.exception.CloudRuntimeException
import org.zstack.test.integration.ZStackTest
import org.zstack.testlib.EnvSpec
import org.zstack.testlib.SubCase

import java.sql.Connection

/**
 * Created by mingjian.deng on 2019/12/28.*/
class GLockCase extends SubCase {
    EnvSpec env
    String lockName = "TestDBLock.lock"
    def lock1
    def lock2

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
        env = env {}
    }

    @Override
    void test() {
        env.create {
            prepare()
            testGLockTimeout()
            testGlock()
            testLockEndsWhenDatabaseGoesAway()
        }

    }

    void prepare() {
    }

    void testGLockTimeout() {
        // test 3 times
        lock1 = new GLock(lockName, 10)
        lock1.lock()
        sleep 100
        try {
            lock1.unlock()
        } catch (CloudRuntimeException e) {
            assert false
        }

        lock1.lock(1)
        sleep 1500
        // glock has been released by wait_timeout, see ZSTAC-25214
        try {
            lock1.unlock()
            assert false
        } catch (CloudRuntimeException e) {
            logger.info(e.message)
        }

        lock1.lock()
        sleep 1500
        try {
            lock1.unlock()
        } catch (CloudRuntimeException e) {
            assert false
        }
    }

    void testGlock() {
        lock1 = new GLock(lockName, 1)
        lock2 = new GLock(lockName, 1)

        long t1 = 0
        long t2 = 0

        Thread.start {
            lock1.lock()
            sleep 100
            lock1.unlock()
            t1 = System.currentTimeMillis()
        }.join()

        Thread.start {
            lock2.lock()
            t2 = System.currentTimeMillis()
            sleep 100
            lock2.unlock()
        }.join()
        logger.debug("locker.debug: t1=${t1}, t2=${t2}")
        assert t1 <= t2
    }

    void testLockEndsWhenDatabaseGoesAway() {
        ComboPooledDataSource origin = bean(DatabaseFacade.class).getDataSource()
        def address = (origin.jdbcUrl =~ /\/\/([^:\/]+):(\d+)/)[0]
        Relay relay = new Relay(address[1] as String, address[2] as int)
        ComboPooledDataSource source = new ComboPooledDataSource(
                // without TLS, the relay reads the queries
                jdbcUrl: origin.jdbcUrl.replace(address[0] as String, "//127.0.0.1:${relay.port}") +
                        (origin.jdbcUrl.contains("?") ? "&" : "?") + "sslMode=DISABLED",
                user: origin.user, password: origin.password,
                testConnectionOnCheckout: true, connectionTesterClassName: origin.connectionTesterClassName,
                initialPoolSize: 1, minPoolSize: 1, maxPoolSize: 1, acquireIncrement: 1)
        DatabaseFacade dbf = [getDataSource: { source }] as DatabaseFacade
        long margin = GLock.answerMargin
        lock1 = new GLock(lockName, 1)
        lock1.setAlsoUseMemoryLock(false)

        try {
            GLock.answerMargin = 1
            lock1.lock()

            // the lock is not given in time
            assert lockInThread(dbf) == "lock[${lockName}] failed, timeout after 1 seconds"
            assert networkTimeout(source) == 0

            // the connection stays open, but no answer comes any more
            relay.silent = true
            String error = lockInThread(dbf)
            assert error.startsWith("[GLock Error]: cannon get DB connection for lock[${lockName}], Communications link failure")

            // neither the memory lock nor the broken connection is left behind
            relay.silent = false
            lock1.unlock()
            lock1 = null
            assert lockInThread(dbf) == null
            assert networkTimeout(source) == 0
        } finally {
            GLock.answerMargin = margin
            source.close()
            relay.close()
            lock1?.unlock()
        }
    }

    private String lockInThread(DatabaseFacade dbf) {
        Throwable error = null
        Thread t = Thread.start {
            GLock lock = new GLock(lockName, 1, dbf)
            try {
                lock.lock()
                lock.unlock()
            } catch (Throwable e) {
                error = e
            }
        }
        t.join(10000)
        assert !t.alive: "the thread still waits for the lock"
        if (error != null && !(error instanceof CloudRuntimeException)) {
            throw error
        }
        return error?.message
    }

    private static int networkTimeout(ComboPooledDataSource source) {
        Connection connection = source.connection
        try {
            return connection.networkTimeout
        } finally {
            connection.close()
        }
    }

    static class Relay {
        static final String QUERY = "select get_lock"
        // a connection gets no answer any more from this query on, the query itself still reaches the database
        volatile boolean silent
        private volatile Socket silenced
        private final ServerSocket server = new ServerSocket(0)
        private final List<Socket> sockets = Collections.synchronizedList([])

        Relay(String host, int dbPort) {
            Thread.startDaemon {
                try {
                    while (true) {
                        Socket client = server.accept()
                        Socket db = new Socket(host, dbPort)
                        sockets.addAll([client, db])
                        pump(client, db)
                        pump(db, client)
                    }
                } catch (IOException ignored) {
                }
            }
        }

        int getPort() {
            return server.localPort
        }

        private void pump(Socket from, Socket to) {
            Thread.startDaemon {
                byte[] buffer = new byte[8192]
                String seen = ""
                try {
                    for (int n = from.inputStream.read(buffer); n > 0; n = from.inputStream.read(buffer)) {
                        // the query may come in two parts
                        seen = seen.drop(seen.length() - QUERY.length() + 1) + new String(buffer, 0, n, "ISO-8859-1")
                        if (silent && seen.contains(QUERY)) {
                            silenced = to
                        }
                        if (from != silenced) {
                            to.outputStream.write(buffer, 0, n)
                        }
                    }
                } catch (IOException ignored) {
                }
                to.close()
            }
        }

        void close() {
            server.close()
            sockets.each { it.close() }
        }
    }
}
