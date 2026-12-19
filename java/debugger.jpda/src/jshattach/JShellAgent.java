/*
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied.  See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */

package jshattach;


import jdk.jshell.execution.RemoteExecutionControl;
import jdk.jshell.execution.Util;
import java.io.*;
import java.net.*;

/** Injected into the debuggee via JDI. Must stay self-contained: one class file, no nested classes. */
public final class JShellAgent {
    private JShellAgent() {}

    /** Binds synchronously (so the port is ready when this returns), serves on a daemon thread. */
    public static int start() throws IOException {
        ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        int port = ss.getLocalPort();
        Thread t = new Thread(() -> serve(ss), "jshell-agent-" + port);
        t.setDaemon(true);
        t.start();
        return port;
    }

    private static void serve(ServerSocket ss) {
        while (!ss.isClosed()) {
            try (Socket s = ss.accept()) {
                ObjectOutputStream out = new ObjectOutputStream(s.getOutputStream());
                out.flush();
                ObjectInputStream in = new ObjectInputStream(s.getInputStream());
                Util.forwardExecutionControl(new RemoteExecutionControl(), in, out);
            } catch (Throwable e) {
                e.printStackTrace();
            }
        }
    }
}