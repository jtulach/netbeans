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
package org.netbeans.modules.java.lsp.server.protocol;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.tools.ToolProvider;
import junit.framework.Test;
import org.eclipse.lsp4j.ConfigurationItem;
import org.eclipse.lsp4j.ConfigurationParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.InitializeParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.WorkDoneProgressCreateParams;
import org.eclipse.lsp4j.WorkspaceFolder;
import org.eclipse.lsp4j.jsonrpc.Launcher;
import org.eclipse.lsp4j.launch.LSPLauncher;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageServer;
import org.netbeans.api.java.classpath.ClassPath;
import org.netbeans.api.sendopts.CommandLine;
import org.netbeans.junit.Manager;
import org.netbeans.junit.NbModuleSuite;
import org.netbeans.junit.NbTestCase;
import org.openide.filesystems.FileObject;
import org.openide.filesystems.FileUtil;
import org.openide.filesystems.URLMapper;
import org.openide.util.NbPreferences;
import org.openide.util.Utilities;

/**
 * Queries in a dependency's sources jar, opened from a Maven project. Runs under
 * {@link NbModuleSuite}: the Maven stack (the embedder and its OSGi-bundled libraries)
 * cannot be enabled by {@link ServerTest}'s classpath-only module system.
 */
public class ServerMavenSourcesTest extends NbTestCase {

    public ServerMavenSourcesTest(String name) {
        super(name);
    }

    public static Test suite() throws IOException {
        // Both lsp.client and java.lsp.server bundle lsp4j; with both enabled the
        // system class loader refuses to load lsp4j classes "arbitrarily from one of"
        // them and this test class, a patch of that loader, cannot even be
        // instantiated. NbModuleSuite cannot disable a module its cluster enables,
        // so hide lsp.client in the user directory the suite will reuse.
        File userDir = new File(Manager.getWorkDirPath(), "userdir0");
        File modules = new File(new File(userDir, "config"), "Modules");
        modules.mkdirs();
        new File(modules, "org-netbeans-modules-lsp-client.xml_hidden").createNewFile();
        return NbModuleSuite.createConfiguration(ServerMavenSourcesTest.class)
                .clusters("extide|ide|java|platform")
                .enableModules(".*")
                .reuseUserDir(true)
                .gui(false)
                .suite();
    }

    private Socket client;
    private Thread serverThread;

    @Override
    protected void setUp() throws Exception {
        System.setProperty("java.awt.headless", Boolean.TRUE.toString());
        System.setProperty("jdk.home", System.getProperty("java.home")); //for j2seplatform
        clearWorkDir();
        ServerSocket srv = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        serverThread = new Thread(() -> {
            try {
                Socket server = srv.accept();
                CommandLine.getDefault().process(new String[] {"--start-java-language-server"}, server.getInputStream(), server.getOutputStream(), System.err, getWorkDir());
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
        serverThread.start();
        client = new Socket(srv.getInetAddress(), srv.getLocalPort());
    }

    @Override
    protected void tearDown() throws Exception {
        client.close();
    }

    /**
     * Hover (and the other queries) in a dependency's sources jar must see the dependency's own
     * classpath. {@code RepositoryMavenCPProvider} (the {@code maven} module) builds the artifact's
     * project model to find it, with no remote repository in the request. When the local repository
     * was filled by another tool, every file carries a Maven Resolver marker naming a repository id
     * this build does not know, and the resolver then reports the artifact's own POM as "present,
     * but unavailable": the model fails and the sources jar gets only its own binary on the compile
     * classpath. Every member whose signature uses a type from another artifact is then erroneous
     * and has no hover, no definition and no documentation, although the consumer project, whose
     * resolution ignores the markers, compiles against both artifacts without an error.
     */
    public void testHoverInDependencySourcesSeesOtherDependencies() throws Exception {
        File repo = new File(getWorkDir(), "repo");
        File libbDir = new File(repo, "g/libb/1.0");
        File libaDir = new File(repo, "g/liba/1.0");
        libbDir.mkdirs();
        libaDir.mkdirs();
        String bCode = "package b;\n" +
                       "\n" +
                       "/** Class B, in its own artifact. */\n" +
                       "public class B {\n" +
                       "}\n";
        String aCode = "package a;\n" +
                       "\n" +
                       "import b.B;\n" +
                       "\n" +
                       "/** Class A. */\n" +
                       "public class A {\n" +
                       "    /** A field of a type from another artifact. */\n" +
                       "    public static final B CONSTANT = new B();\n" +
                       "\n" +
                       "    /** Uses only this artifact's types. */\n" +
                       "    public int ownOnly() { return 0; }\n" +
                       "\n" +
                       "    /** Uses a type from another artifact. */\n" +
                       "    public void withB(B b) { }\n" +
                       "}\n";
        File libbJar = new File(libbDir, "libb-1.0.jar");
        File libaJar = new File(libaDir, "liba-1.0.jar");
        File libaSources = new File(libaDir, "liba-1.0-sources.jar");
        compileToJar(libbJar, Collections.emptyList(), "b/B.java", bCode);
        compileToJar(libaJar, Collections.singletonList(libbJar), "a/A.java", aCode);
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(libaSources))) {
            jar.putNextEntry(new JarEntry("a/A.java"));
            jar.write(aCode.getBytes(StandardCharsets.UTF_8));
            jar.closeEntry();
        }
        writeFile(new File(libbDir, "libb-1.0.pom"),
                  "<project xmlns='http://maven.apache.org/POM/4.0.0'>\n" +
                  "  <modelVersion>4.0.0</modelVersion>\n" +
                  "  <groupId>g</groupId><artifactId>libb</artifactId><version>1.0</version>\n" +
                  "</project>\n");
        writeFile(new File(libaDir, "liba-1.0.pom"),
                  "<project xmlns='http://maven.apache.org/POM/4.0.0'>\n" +
                  "  <modelVersion>4.0.0</modelVersion>\n" +
                  "  <groupId>g</groupId><artifactId>liba</artifactId><version>1.0</version>\n" +
                  "  <dependencies>\n" +
                  "    <dependency><groupId>g</groupId><artifactId>libb</artifactId><version>1.0</version></dependency>\n" +
                  "  </dependencies>\n" +
                  "</project>\n");
        // Maven Resolver's markers: every file was cached from a repository this build does not
        // know (a mirror, or a cache filled by another tool). Without the markers the test passes.
        writeFile(new File(libbDir, "_remote.repositories"),
                  "libb-1.0.pom>mirror-0123456789abcdef=\n" +
                  "libb-1.0.jar>mirror-0123456789abcdef=\n");
        writeFile(new File(libaDir, "_remote.repositories"),
                  "liba-1.0.pom>mirror-0123456789abcdef=\n" +
                  "liba-1.0.jar>mirror-0123456789abcdef=\n" +
                  "liba-1.0-sources.jar>mirror-0123456789abcdef=\n");
        File settings = new File(getWorkDir(), "settings.xml");
        writeFile(settings,
                  "<settings xmlns='http://maven.apache.org/SETTINGS/1.0.0'>\n" +
                  "  <localRepository>" + repo.getAbsolutePath() + "</localRepository>\n" +
                  "  <offline>true</offline>\n" +
                  "</settings>\n");
        // EmbedderFactory.setUserSettingsXmlFile, without a compile-time dependency on the embedder.
        NbPreferences.root().node("org/netbeans/modules/maven").put("userSettingsXml", settings.getAbsolutePath());

        File prj = new File(getWorkDir(), "prj");
        File src = new File(prj, "src/main/java/p/Main.java");
        src.getParentFile().mkdirs();
        writeFile(new File(prj, "pom.xml"),
                  "<project xmlns='http://maven.apache.org/POM/4.0.0'>\n" +
                  "  <modelVersion>4.0.0</modelVersion>\n" +
                  "  <groupId>g</groupId><artifactId>consumer</artifactId><version>1.0</version>\n" +
                  "  <properties><maven.compiler.release>17</maven.compiler.release></properties>\n" +
                  "  <dependencies>\n" +
                  "    <dependency><groupId>g</groupId><artifactId>liba</artifactId><version>1.0</version></dependency>\n" +
                  "    <dependency><groupId>g</groupId><artifactId>libb</artifactId><version>1.0</version></dependency>\n" +
                  "  </dependencies>\n" +
                  "</project>\n");
        String mainCode = "package p;\n" +
                          "public class Main {\n" +
                          "    public static void main(String... args) {\n" +
                          "        new a.A().withB(a.A.CONSTANT);\n" +
                          "    }\n" +
                          "}\n";
        writeFile(src, mainCode);
        FileUtil.refreshFor(getWorkDir());
        // What the repository classpath provider logs about the artifact's project model.
        List<String> modelLog = Collections.synchronizedList(new ArrayList<>());
        Logger providerLog = Logger.getLogger("org.netbeans.modules.maven.queries.RepositoryMavenCPProvider");
        providerLog.setLevel(Level.FINER);
        providerLog.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                modelLog.add(record.getMessage() + (record.getParameters() != null ? " " + Arrays.toString(record.getParameters()) : "")
                             + (record.getThrown() != null ? ": " + record.getThrown() : ""));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        });
        CountDownLatch indexingComplete = new CountDownLatch(1);
        Map<String, List<Diagnostic>> diagnostics = new ConcurrentHashMap<>();
        LanguageClient languageClient = new LanguageClient() {
                @Override
                public void telemetryEvent(Object arg0) {
                }

                @Override
                public void publishDiagnostics(PublishDiagnosticsParams params) {
                    synchronized (diagnostics) {
                        diagnostics.put(params.getUri(), params.getDiagnostics());
                        diagnostics.notifyAll();
                    }
                }

                @Override
                public CompletableFuture<List<Object>> configuration(ConfigurationParams params) {
                    // The server takes the Maven user settings from the client's configuration
                    // and clears the preference when the client has none.
                    List<Object> values = new ArrayList<>();
                    for (ConfigurationItem item : params.getItems()) {
                        values.add(item.getSection().endsWith("maven.userSettings") ? settings.getAbsolutePath() : null);
                    }
                    return CompletableFuture.completedFuture(values);
                }

                @Override
                public CompletableFuture<Void> createProgress(WorkDoneProgressCreateParams params) {
                    return CompletableFuture.completedFuture(null);
                }

                @Override
                public void showMessage(MessageParams params) {
                    if (Server.INDEXING_COMPLETED.equals(params.getMessage())) {
                        indexingComplete.countDown();
                    }
                }

                @Override
                public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams arg0) {
                    return CompletableFuture.completedFuture(new MessageActionItem(arg0.getActions().get(0).getTitle()));
                }

                @Override
                public void logMessage(MessageParams arg0) {
                }
            };
        Launcher<LanguageServer> serverLauncher = LSPLauncher.createClientLauncher(languageClient, client.getInputStream(), client.getOutputStream());
        serverLauncher.startListening();
        LanguageServer server = serverLauncher.getRemoteProxy();
        InitializeParams initParams = new InitializeParams();
        initParams.setWorkspaceFolders(Collections.singletonList(new WorkspaceFolder(toURI(prj), "consumer")));
        server.initialize(initParams).get();
        indexingComplete.await();

        // The consumer resolves both artifacts: its code compiles and hover on its use of them works.
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(toURI(src), "java", 0, mainCode)));
        List<Diagnostic> mainDiagnostics = awaitDiagnostics(diagnostics, toURI(src));
        assertEquals("no errors in the consumer's code: " + mainDiagnostics, Collections.emptyList(),
                     mainDiagnostics.stream().filter(d -> d.getSeverity() == DiagnosticSeverity.Error).collect(Collectors.toList()));
        Hover ownHover = server.getTextDocumentService().hover(new HoverParams(new TextDocumentIdentifier(toURI(src)), new Position(3, 18))).get();
        assertNotNull("hover on a.A().withB(...) from the consumer's own code", ownHover);

        // The dependency's sources, as a client opens them after a go-to-definition.
        String aUri = "jar:" + libaSources.toURI() + "!/a/A.java";
        server.getTextDocumentService().didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(aUri, "java", 0, aCode)));
        Hover ownOnly = server.getTextDocumentService().hover(new HoverParams(new TextDocumentIdentifier(aUri), new Position(10, 15))).get();
        assertNotNull("hover on ownOnly(), whose signature uses this artifact's types only", ownOnly);
        assertTrue(ownOnly.getContents().getRight().getValue().contains("ownOnly"));
        // The server runs in this VM: the classpath it gave the document, for the failure message.
        FileObject aFile = URLMapper.findFileObject(new URL(aUri));
        assertNotNull(aUri, aFile);
        ClassPath aCompile = ClassPath.getClassPath(aFile, ClassPath.COMPILE);
        Hover withB = server.getTextDocumentService().hover(new HoverParams(new TextDocumentIdentifier(aUri), new Position(13, 16))).get();
        assertNotNull("hover on withB(B), whose signature uses the other artifact's type; compile classpath " + aCompile + "; project model: " + modelLog, withB);
        assertTrue(withB.getContents().getRight().getValue().contains("Uses a type from another artifact"));
        Hover constant = server.getTextDocumentService().hover(new HoverParams(new TextDocumentIdentifier(aUri), new Position(7, 26))).get();
        assertNotNull("hover on CONSTANT, a field of the other artifact's type", constant);
        List<? extends Location> bDefinition = server.getTextDocumentService().definition(new DefinitionParams(new TextDocumentIdentifier(aUri), new Position(13, 22))).get().getLeft();
        assertEquals("definition of B from the dependency's sources", 1, bDefinition.size());
    }

    private static List<Diagnostic> awaitDiagnostics(Map<String, List<Diagnostic>> diagnostics, String uri) throws InterruptedException {
        long deadline = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(2);
        synchronized (diagnostics) {
            while (!diagnostics.containsKey(uri)) {
                long left = deadline - System.currentTimeMillis();
                assertTrue("diagnostics for " + uri + " published", left > 0);
                diagnostics.wait(left);
            }
            return diagnostics.get(uri);
        }
    }

    private static String toURI(File f) {
        return Utilities.toURI(f).toString();
    }

    private static void writeFile(File f, String content) throws IOException {
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    /** Compiles one source against the given jars and packs the classes into a jar. */
    private void compileToJar(File jar, List<File> classpath, String sourcePath, String code) throws IOException {
        File work = new File(getWorkDir(), jar.getName() + "-build");
        File srcFile = new File(work, "src/" + sourcePath);
        File classes = new File(work, "classes");
        writeFile(srcFile, code);
        classes.mkdirs();
        List<String> args = new ArrayList<>(Arrays.asList("-d", classes.getAbsolutePath(), "-proc:none"));
        if (!classpath.isEmpty()) {
            args.add("-cp");
            args.add(classpath.stream().map(File::getAbsolutePath).collect(Collectors.joining(File.pathSeparator)));
        }
        args.add(srcFile.getAbsolutePath());
        assertEquals("javac of " + sourcePath, 0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(new String[0])));
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar))) {
            Path root = classes.toPath();
            try (Stream<Path> files = Files.walk(root)) {
                for (Path p : (Iterable<Path>) files.filter(Files::isRegularFile)::iterator) {
                    out.putNextEntry(new JarEntry(root.relativize(p).toString().replace(File.separatorChar, '/')));
                    out.write(Files.readAllBytes(p));
                    out.closeEntry();
                }
            }
        }
    }
}
