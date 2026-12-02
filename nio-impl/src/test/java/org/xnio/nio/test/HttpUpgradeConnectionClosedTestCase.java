/*
 * JBoss, Home of Professional Open Source.
 * Copyright 2026 Red Hat, Inc., and individual contributors
 * as indicated by the @author tags.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.xnio.nio.test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;
import org.xnio.ChannelListener;
import org.xnio.IoFuture;
import org.xnio.OptionMap;
import org.xnio.Options;
import org.xnio.Xnio;
import org.xnio.XnioWorker;
import org.xnio.channels.BoundChannel;
import org.xnio.http.HandshakeChecker;
import org.xnio.http.HttpUpgrade;

/**
 * Test for closing the connection when the peer resets it during an {@link HttpUpgrade} (XNIO-451).
 *
 * @author <a href="mailto:rarosa@redhat.com">Rafael Rosa</a>
 */
public class HttpUpgradeConnectionClosedTestCase {

    private static final String WORKER_NAME = "http-upgrade-test";
    private static final String KEY_STORE = "keystore.jks";
    private static final String KEY_STORE_PASSWORD = "jboss-remoting-test";
    private static final Map<String, String> HEADERS = Collections.singletonMap("Upgrade", "test");
    private static final long CPU_SAMPLE_MILLIS = 2000;

    private Xnio xnio;
    private XnioWorker worker;
    private ServerSocket server;
    private Thread serverThread;

    @BeforeClass
    public static void setKeyStoreAndTrustStore() {
        final URL storePath = HttpUpgradeConnectionClosedTestCase.class.getClassLoader().getResource(KEY_STORE);
        if (System.getProperty("javax.net.ssl.keyStore") == null) {
            System.setProperty("javax.net.ssl.keyStore", storePath.getFile());
        }
        if (System.getProperty("javax.net.ssl.keyStorePassword") == null) {
            System.setProperty("javax.net.ssl.keyStorePassword", KEY_STORE_PASSWORD);
        }
        if (System.getProperty("javax.net.ssl.trustStore") == null) {
            System.setProperty("javax.net.ssl.trustStore", storePath.getFile());
        }
        if (System.getProperty("javax.net.ssl.trustStorePassword") == null) {
            System.setProperty("javax.net.ssl.trustStorePassword", KEY_STORE_PASSWORD);
        }
    }

    @Before
    public void setUp() throws Exception {
        xnio = Xnio.getInstance("nio", HttpUpgradeConnectionClosedTestCase.class.getClassLoader());
        worker = xnio.createWorker(OptionMap.create(Options.WORKER_NAME, WORKER_NAME, Options.WORKER_IO_THREADS, 1));
        server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    }

    @After
    public void tearDown() throws Exception {
        if (server != null) {
            server.close();
        }
        if (serverThread != null) {
            serverThread.join(5000);
        }
        if (worker != null) {
            worker.shutdownNow();
            worker.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * The scenario from XNIO-451: TLS connection reset by the peer while waiting for the upgrade response.
     */
    @Test
    public void testTlsConnectionResetBeforeResponse() throws Exception {
        startServer(true);
        final AtomicReference<BoundChannel> boundChannel = new AtomicReference<>();
        final IoFuture<?> future = HttpUpgrade.performUpgrade(worker, xnio.getSslProvider(OptionMap.EMPTY), null,
                uri("https"), HEADERS, c -> {}, bindListener(boundChannel), OptionMap.EMPTY, (HandshakeChecker) null);

        assertUpgradeFailedAndConnectionClosed(future, boundChannel);
        assertIoThreadNotSpinning();
    }

    /**
     * Same scenario over plain TCP: the read side is terminated, but the connection must be closed as well.
     */
    @Test
    public void testTcpConnectionResetBeforeResponse() throws Exception {
        startServer(false);
        final AtomicReference<BoundChannel> boundChannel = new AtomicReference<>();
        final IoFuture<?> future = HttpUpgrade.performUpgrade(worker, null, uri("http"), HEADERS, c -> {},
                bindListener(boundChannel), OptionMap.EMPTY, (HandshakeChecker) null);

        assertUpgradeFailedAndConnectionClosed(future, boundChannel);
        assertIoThreadNotSpinning();
    }

    /**
     * Starts a server that accepts a single connection, reads the upgrade request and resets the connection
     * without sending any response.
     */
    private void startServer(final boolean tls) {
        serverThread = new Thread(() -> {
            try (Socket raw = server.accept()) {
                Socket socket = raw;
                if (tls) {
                    final SSLSocket sslSocket = (SSLSocket) ((SSLSocketFactory) SSLContext.getDefault().getSocketFactory())
                            .createSocket(raw, null, raw.getPort(), false);
                    sslSocket.setUseClientMode(false);
                    socket = sslSocket;
                }
                final BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
                String line;
                do {
                    line = in.readLine();
                } while (line != null && !line.isEmpty());
                // with SO_LINGER 0, closing the socket (end of try block) sends a TCP RST instead of a FIN
                raw.setSoLinger(true, 0);
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, "http-upgrade-test-server");
        serverThread.start();
    }

    private URI uri(final String scheme) throws Exception {
        return new URI(scheme + "://localhost:" + server.getLocalPort() + "/");
    }

    private static ChannelListener<BoundChannel> bindListener(final AtomicReference<BoundChannel> boundChannel) {
        return boundChannel::set;
    }

    private static void assertUpgradeFailedAndConnectionClosed(final IoFuture<?> future,
            final AtomicReference<BoundChannel> boundChannel) {
        assertEquals(IoFuture.Status.FAILED, future.await(10, TimeUnit.SECONDS));
        assertNotNull("Connection was never bound", boundChannel.get());
        assertFalse("Connection must be closed after the upgrade fails", boundChannel.get().isOpen());
    }

    private static void assertIoThreadNotSpinning() throws InterruptedException {
        final Thread ioThread = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().startsWith(WORKER_NAME + " I/O"))
                .findFirst().orElseThrow(() -> new AssertionError("I/O thread not found"));
        final ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        final long before = threadMXBean.getThreadCpuTime(ioThread.getId());
        Thread.sleep(CPU_SAMPLE_MILLIS);
        final long cpuMillis = TimeUnit.NANOSECONDS.toMillis(threadMXBean.getThreadCpuTime(ioThread.getId()) - before);
        assertTrue("I/O thread used " + cpuMillis + "ms of CPU in " + CPU_SAMPLE_MILLIS
                + "ms after the upgrade failed; it is looping", cpuMillis < CPU_SAMPLE_MILLIS / 4);
    }
}
