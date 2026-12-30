package com.codeaddict.worker;

import java.util.List;

/** Hard-coded sample catalogue for the prototype run. */
public final class Samples {

    private Samples() {
    }

    public static List<Sample> all() {
        return List.of(
                // --- Python (limits unchanged: 5 s, single container) ---
                new Sample(
                        "hello",
                        "Hello world",
                        """
                        print('Hello from the CodeAddict worker sandbox!')
                        """
                ),
                new Sample(
                        "infinite-loop",
                        "Infinite loop (must hit the 5s timeout)",
                        """
                        import time
                        while True:
                            time.sleep(0.1)
                        """
                ),
                new Sample(
                        "memory-hog",
                        "Allocate more than the 256 MB memory limit (must be OOM killed)",
                        """
                        data = bytearray()
                        chunk = b'x' * (16 * 1024 * 1024)
                        while True:
                            data += chunk
                        """
                ),
                new Sample(
                        "network-access",
                        "Try to reach the network (must fail with a real error)",
                        """
                        import sys
                        import socket
                        try:
                            sock = socket.create_connection(('example.com', 80), timeout=3)
                            print('UNEXPECTED: network reachable')
                            sock.close()
                            sys.exit(2)
                        except Exception as exc:
                            print('EXPECTED network denial, real error:')
                            print(type(exc).__name__ + ': ' + str(exc))
                            sys.exit(3)
                        """
                ),
                new Sample(
                        "write-outside-tmp",
                        "Write outside /tmp (must fail with a real error)",
                        """
                        import sys
                        path = '/codeaddict-outside-tmp.txt'
                        try:
                            with open(path, 'w') as handle:
                                handle.write('should not be possible')
                            print('UNEXPECTED: wrote ' + path)
                            sys.exit(2)
                        except Exception as exc:
                            print('EXPECTED write denial at ' + path + ', real error:')
                            print(type(exc).__name__ + ': ' + str(exc))
                            sys.exit(4)
                        """
                ),
                new Sample(
                        "runtime-error",
                        "Runtime error (1/0)",
                        """
                        print('about to divide by zero')
                        print(1 / 0)
                        """
                ),
                new Sample(
                        "endless-print",
                        "Print endlessly (log flood; capped output, timeout kill)",
                        """
                        i = 0
                        while True:
                            print('flood line ' + str(i))
                            i += 1
                        """
                ),
                // --- Java (compile container 10 s; run 2 s, 256 MB container, 192 MB heap) ---
                new Sample(
                        "java-hello",
                        "Java hello world",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                System.out.println("Hello from the CodeAddict Java sandbox!");
                            }
                        }
                        """
                ),
                new Sample(
                        "java-compile-error",
                        "Java compile error (missing semicolon; keep line number)",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                int answer = 42
                                System.out.println(answer);
                            }
                        }
                        """
                ),
                new Sample(
                        "java-infinite-loop",
                        "Java infinite loop (must hit the 2s run limit)",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                while (true) {
                                }
                            }
                        }
                        """
                ),
                new Sample(
                        "java-memory-hog",
                        "Java memory hog (JVM OutOfMemoryError below the 256 MB container limit)",
                        Language.JAVA,
                        """
                        import java.util.ArrayList;
                        import java.util.List;

                        public class Main {
                            public static void main(String[] args) {
                                List<byte[]> keep = new ArrayList<>();
                                while (true) {
                                    keep.add(new byte[16 * 1024 * 1024]);
                                }
                            }
                        }
                        """
                ),
                new Sample(
                        "java-output-flood-100k",
                        "Java finite output ~100 KB, exits normally (must be OUTPUT_LIMIT)",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                StringBuilder pad = new StringBuilder();
                                for (int i = 0; i < 1024; i++) {
                                    pad.append('x');
                                }
                                String line = pad.toString();
                                for (int i = 0; i < 100; i++) {
                                    System.out.println(i + " " + line);
                                }
                            }
                        }
                        """
                ),
                new Sample(
                        "java-output-flood-2m",
                        "Java finite output ~2 MB, exits normally (must stay OUTPUT_LIMIT despite log rotation)",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                StringBuilder pad = new StringBuilder();
                                for (int i = 0; i < 1024; i++) {
                                    pad.append('x');
                                }
                                String line = pad.toString();
                                for (int i = 0; i < 2000; i++) {
                                    System.out.println(i + " " + line);
                                }
                            }
                        }
                        """
                ),
                new Sample(
                        "java-runtime-exception",
                        "Java uncaught ArithmeticException (must report the exception class)",
                        Language.JAVA,
                        """
                        public class Main {
                            public static void main(String[] args) {
                                System.out.println("about to divide by zero");
                                System.out.println(1 / 0);
                            }
                        }
                        """
                ),
                new Sample(
                        "java-network-access",
                        "Java tries the network (must fail with a real error)",
                        Language.JAVA,
                        """
                        import java.net.Socket;

                        public class Main {
                            public static void main(String[] args) {
                                try {
                                    Socket socket = new Socket("example.com", 80);
                                    socket.close();
                                    System.out.println("UNEXPECTED: network reachable");
                                    System.exit(2);
                                } catch (Exception e) {
                                    System.out.println("EXPECTED network denial, real error:");
                                    System.out.println(e.getClass().getName() + ": " + e.getMessage());
                                    System.exit(3);
                                }
                            }
                        }
                        """
                ),
                new Sample(
                        "java-write-outside-tmp",
                        "Java writes outside /tmp (must fail with a real error)",
                        Language.JAVA,
                        """
                        import java.io.FileOutputStream;

                        public class Main {
                            public static void main(String[] args) {
                                String path = "/codeaddict-outside-tmp.txt";
                                try {
                                    new FileOutputStream(path).close();
                                    System.out.println("UNEXPECTED: wrote " + path);
                                    System.exit(2);
                                } catch (Exception e) {
                                    System.out.println("EXPECTED write denial at " + path + ", real error:");
                                    System.out.println(e.getClass().getName() + ": " + e.getMessage());
                                    System.exit(4);
                                }
                            }
                        }
                        """
                )
        );
    }
}
