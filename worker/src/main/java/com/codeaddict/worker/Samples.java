package com.codeaddict.worker;

import java.util.List;

/** Hard-coded sample catalogue for the prototype run. */
public final class Samples {

    private Samples() {
    }

    public static List<Sample> all() {
        return List.of(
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
                )
        );
    }
}
