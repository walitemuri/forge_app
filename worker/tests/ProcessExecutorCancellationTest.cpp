#include "ProcessExecutor.h"

#include <chrono>
#include <csignal>
#include <cstdlib>
#include <fcntl.h>
#include <future>
#include <iostream>
#include <thread>
#include <unistd.h>

using namespace std::chrono_literals;

namespace {

// Model a runner exiting on TERM while a tool ignores TERM and has its own logs.
int runFixture(const char* path) {
    const pid_t child = fork();
    if (child < 0) {
        return 1;
    }
    alarm(15);
    if (child == 0) {
        signal(SIGTERM, SIG_IGN);
        const int output = open("/dev/null", O_WRONLY);
        if (dup2(output, STDOUT_FILENO) < 0 || dup2(output, STDERR_FILENO) < 0) {
            return 1;
        }
        close(output);
        const int marker = open(path, O_RDWR);
        struct flock lock{};
        lock.l_type = F_WRLCK;
        lock.l_whence = SEEK_SET;
        if (fcntl(marker, F_SETLK, &lock) == -1) {
            return 1;
        }
    }
    for (;;) {
        pause();
    }
}

// The OS drops this lock at process exit, even before the orphan is reaped.
pid_t toolHoldingLock(int marker) {
    struct flock lock{};
    lock.l_type = F_WRLCK;
    lock.l_whence = SEEK_SET;
    if (fcntl(marker, F_GETLK, &lock) == -1) {
        return -1;
    }
    return lock.l_type == F_UNLCK ? 0 : lock.l_pid;
}

} // namespace

int main(int argc, char** argv) {
    if (argc == 3 && std::string(argv[1]) == "--fixture") {
        return runFixture(argv[2]);
    }

    char path[] = "/tmp/forge-cancel-XXXXXX";
    const int marker = mkstemp(path);
    if (marker < 0) {
        return 1;
    }
    auto cancel = std::make_shared<std::atomic<bool>>(false);
    auto job = std::async(std::launch::async, [&] {
        return executeProcess(argv[0], {"--fixture", path}, 8, cancel);
    });
    auto deadline = std::chrono::steady_clock::now() + 5s;
    while (toolHoldingLock(marker) == 0 && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(10ms);
    }
    const pid_t tool = toolHoldingLock(marker);
    cancel->store(true);
    const auto result = job.get();

    deadline = std::chrono::steady_clock::now() + 1s;
    while (toolHoldingLock(marker) > 0 && std::chrono::steady_clock::now() < deadline) {
        std::this_thread::sleep_for(10ms);
    }
    const pid_t survivor = toolHoldingLock(marker);
    if (tool > 0 && survivor == tool) {
        kill(tool, SIGKILL);
    }
    close(marker);
    unlink(path);
    if (tool <= 0 || !result.cancelled || result.timedOut || survivor != 0) {
        std::cerr << "Cancellation failed: tool=" << tool << " survivor=" << survivor
                  << " exit=" << result.exitCode << '\n';
        return 1;
    }
    return 0;
}
