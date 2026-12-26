package com.codeaddict.worker;

import java.time.Duration;
import java.util.List;

/**
 * Runs one docker CLI command and returns its result. Extracted from
 * DockerCli so that tests can inject a fake implementation without touching
 * real Docker.
 */
@FunctionalInterface
interface CommandRunner {
    DockerCli.CmdResult run(List<String> args, Duration timeout);
}
