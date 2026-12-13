#include <grpcpp/grpcpp.h>

#include <algorithm>
#include <chrono>
#include <cstdint>
#include <fstream>
#include <filesystem>
#include <cstdlib>
#include <iomanip>
#include <iostream>
#include <memory>
#include <random>
#include <sstream>
#include <string>
#include <thread>
#include <utility>

#include "ProcessExecutor.h"
#include "ReliableEventSender.h"
#include "TaskExecutorPool.h"
#include "forge.grpc.pb.h"

#ifdef __APPLE__
#include <mach/mach.h>
#include <mach/mach_host.h>
#include <sys/sysctl.h>
#else
#include <sys/sysinfo.h>
#endif

#include <unistd.h>


struct CpuTimes
{
    uint64_t idle;
    uint64_t total;
};


using CommandStream =
    ReliableEventSender::CommandStream;


std::string getHostname()
{
    char hostname[256]{};

    if (gethostname(
            hostname,
            sizeof(hostname)) == 0)
    {
        return hostname;
    }

    return "unknown";
}


std::string generateSessionId()
{
    std::random_device randomDevice;

    std::mt19937_64 generator(
        randomDevice()
    );


    std::ostringstream output;

    output
        << std::hex
        << std::setfill('0')
        << std::setw(16)
        << generator()
        << std::setw(16)
        << generator();


    return output.str();
}


uint64_t getTotalMemoryBytes()
{
#ifdef __APPLE__

    uint64_t memory = 0;

    size_t length =
        sizeof(memory);

    if (sysctlbyname(
            "hw.memsize",
            &memory,
            &length,
            nullptr,
            0) == 0)
    {
        return memory;
    }

    return 0;

#else

    struct sysinfo info{};

    if (sysinfo(&info) == 0)
    {
        return
            static_cast<uint64_t>(
                info.totalram
            )
            *
            static_cast<uint64_t>(
                info.mem_unit
            );
    }

    return 0;

#endif
}


uint64_t getMemoryUsedBytes()
{
#ifdef __APPLE__

    mach_msg_type_number_t count =
        HOST_VM_INFO64_COUNT;

    vm_statistics64_data_t vmStats{};

    mach_port_t host =
        mach_host_self();


    kern_return_t result =
        host_statistics64(
            host,
            HOST_VM_INFO64,
            reinterpret_cast<
                host_info64_t
            >(
                &vmStats
            ),
            &count
        );


    if (result != KERN_SUCCESS)
    {
        return 0;
    }


    vm_size_t pageSize = 0;


    if (host_page_size(
            host,
            &pageSize) != KERN_SUCCESS)
    {
        return 0;
    }


    const uint64_t usedPages =
        static_cast<uint64_t>(
            vmStats.active_count
        )
        +
        static_cast<uint64_t>(
            vmStats.wire_count
        )
        +
        static_cast<uint64_t>(
            vmStats.compressor_page_count
        );


    return usedPages *
        static_cast<uint64_t>(
            pageSize
        );

#else

    std::ifstream file(
        "/proc/meminfo"
    );

    std::string line;

    uint64_t totalKb = 0;
    uint64_t availableKb = 0;


    while (std::getline(
            file,
            line))
    {
        std::istringstream stream(
            line
        );

        std::string key;
        uint64_t value = 0;

        stream
            >> key
            >> value;


        if (key == "MemTotal:")
        {
            totalKb = value;
        }
        else if (
            key == "MemAvailable:")
        {
            availableKb = value;
        }


        if (totalKb > 0
                && availableKb > 0)
        {
            break;
        }
    }


    if (totalKb == 0
            || totalKb < availableKb)
    {
        return 0;
    }


    return (
        totalKb - availableKb
    ) * 1024;

#endif
}


CpuTimes readCpuTimes()
{
#ifdef __APPLE__

    host_cpu_load_info_data_t cpuInfo{};

    mach_msg_type_number_t count =
        HOST_CPU_LOAD_INFO_COUNT;


    kern_return_t result =
        host_statistics(
            mach_host_self(),
            HOST_CPU_LOAD_INFO,
            reinterpret_cast<
                host_info_t
            >(
                &cpuInfo
            ),
            &count
        );


    if (result != KERN_SUCCESS)
    {
        return {0, 0};
    }


    const uint64_t user =
        cpuInfo.cpu_ticks[
            CPU_STATE_USER
        ];

    const uint64_t system =
        cpuInfo.cpu_ticks[
            CPU_STATE_SYSTEM
        ];

    const uint64_t idle =
        cpuInfo.cpu_ticks[
            CPU_STATE_IDLE
        ];

    const uint64_t nice =
        cpuInfo.cpu_ticks[
            CPU_STATE_NICE
        ];


    return {
        idle,
        user
            + system
            + idle
            + nice
    };

#else

    std::ifstream file(
        "/proc/stat"
    );

    std::string cpu;

    uint64_t user = 0;
    uint64_t nice = 0;
    uint64_t system = 0;
    uint64_t idle = 0;
    uint64_t iowait = 0;
    uint64_t irq = 0;
    uint64_t softirq = 0;
    uint64_t steal = 0;


    file
        >> cpu
        >> user
        >> nice
        >> system
        >> idle
        >> iowait
        >> irq
        >> softirq
        >> steal;


    const uint64_t idleTime =
        idle + iowait;


    const uint64_t totalTime =
        user
        + nice
        + system
        + idle
        + iowait
        + irq
        + softirq
        + steal;


    return {
        idleTime,
        totalTime
    };

#endif
}


double calculateCpuUsage(
    const CpuTimes& previous,
    const CpuTimes& current)
{
    if (current.total < previous.total
            || current.idle < previous.idle)
    {
        return 0.0;
    }


    const uint64_t totalDelta =
        current.total
        - previous.total;

    const uint64_t idleDelta =
        current.idle
        - previous.idle;


    if (totalDelta == 0)
    {
        return 0.0;
    }


    return
        100.0
        *
        static_cast<double>(
            totalDelta - idleDelta
        )
        /
        static_cast<double>(
            totalDelta
        );
}


void handleControllerMessage(
    const forge::v1::ControllerMessage& message,
    TaskExecutorPool& executorPool,
    ReliableEventSender& eventSender)
{
    // ========================================================
    // ACK for reliable worker event
    // ========================================================

    if (message.has_event_ack())
    {
        eventSender.acknowledge(
            message
                .event_ack()
                .event_id()
        );

        return;
    }


    // ========================================================
    // New task assignment
    // ========================================================

    if (message.has_task_assignment())
    {
        const auto& task =
            message.task_assignment();


        std::cout << "\n";

        std::cout
            << "=== TASK RECEIVED ===\n";

        std::cout
            << "Task ID: "
            << task.task_id()
            << "\n";

        std::cout
            << "Attempt ID: "
            << task.attempt_id()
            << "\n";

        std::cout
            << "Command: "
            << task.command()
            << "\n";

        std::cout
            << "Timeout: "
            << task.timeout_seconds()
            << " seconds\n";

        std::cout
            << "Queueing task...\n";

        std::cout
            << "=====================\n";


        executorPool.submit(
            task
        );

        return;
    }


    // ========================================================
    // Cancel existing attempt
    // ========================================================

    if (message.has_cancel_task())
    {
        const auto& cancellation =
            message.cancel_task();


        bool found =
            executorPool.cancel(
                cancellation.attempt_id()
            );


        std::cout << "\n";

        std::cout
            << "=== CANCEL RECEIVED ===\n";

        std::cout
            << "Task ID: "
            << cancellation.task_id()
            << "\n";

        std::cout
            << "Attempt ID: "
            << cancellation.attempt_id()
            << "\n";

        std::cout
            << "Found: "
            << (
                found
                    ? "yes"
                    : "no"
            )
            << "\n";

        std::cout
            << "=======================\n";

        return;
    }
}


int main(
    int argc,
    char* argv[])
{
    std::string controllerAddress =
        "localhost:50051";


    for (int i = 1;
         i < argc;
         ++i)
    {
        std::string argument =
            argv[i];

        const std::string prefix =
            "--controller=";


        if (argument.rfind(
                prefix,
                0) == 0)
        {
            controllerAddress =
                argument.substr(
                    prefix.length()
                );
        }
    }


    const std::string hostname =
        getHostname();


    const char* configuredWorkerId =
        std::getenv(
            "FORGE_WORKER_ID"
        );


    const std::string workerId =
        configuredWorkerId != nullptr
            && configuredWorkerId[0] != '\0'
                ? configuredWorkerId
                : hostname + "-worker";

    /*
     * Unique identity for this exact worker process.
     *
     * workerId survives process restarts conceptually.
     * sessionId does not.
     */
    const std::string sessionId =
        generateSessionId();


    unsigned int cpuCores =
        std::thread::hardware_concurrency();


    if (cpuCores == 0)
    {
        cpuCores = 1;
    }


    const uint64_t totalMemoryBytes =
        getTotalMemoryBytes();


#ifdef __APPLE__
    const std::string operatingSystem =
        "macOS";
#else
    const std::string operatingSystem =
        "Linux";
#endif


    std::cout
        << "Controller: "
        << controllerAddress
        << "\n";

    std::cout
        << "Forge Worker starting...\n";

    std::cout
        << "Hostname: "
        << hostname
        << "\n";

    std::cout
        << "Worker ID: "
        << workerId
        << "\n";

    std::cout
        << "Session ID: "
        << sessionId
        << "\n";

    std::cout
        << "CPU cores: "
        << cpuCores
        << "\n";

    std::cout
        << "Memory: "
        << totalMemoryBytes
        << " bytes\n";

    std::cout
        << "OS: "
        << operatingSystem
        << "\n";


    // ========================================================
    // Shared gRPC channel
    // ========================================================

    auto channel =
        grpc::CreateChannel(
            controllerAddress,
            grpc::InsecureChannelCredentials()
        );


    // ========================================================
    // Reliable outbound worker event queue
    // ========================================================

    std::filesystem::path outboxRoot;


    if (const char* configured =
            std::getenv("FORGE_OUTBOX_DIR"))
    {
        outboxRoot =
            configured;
    }
    else if (const char* home =
            std::getenv("HOME"))
    {
        outboxRoot =
            std::filesystem::path(home)
            / ".forge"
            / "outbox";
    }
    else
    {
        outboxRoot =
            std::filesystem::current_path()
            / ".forge"
            / "outbox";
    }


    const std::filesystem::path
        workerOutboxDirectory =
            outboxRoot
            / workerId;


    auto eventSender =
        std::make_shared<
            ReliableEventSender
        >(
            workerOutboxDirectory
        );


    // ========================================================
    // Executor pool
    // ========================================================

    const std::size_t executorThreads =
        std::max<std::size_t>(
            1,
            std::min<std::size_t>(
                static_cast<std::size_t>(
                    cpuCores
                ),
                4
            )
        );


    std::cout
        << "Executor threads: "
        << executorThreads
        << "\n";


    TaskExecutorPool executorPool(

        executorThreads,


        // ====================================================
        // Task started
        // ====================================================

        [eventSender, sessionId](
            const forge::v1::TaskAssignment& task)
        {
            forge::v1::WorkerMessage message;

            auto* accepted =
                message.mutable_task_accepted();


            /*
             * Stable deterministic ID.
             *
             * If this event is replayed after a disconnect,
             * it keeps the same identity.
             */
            const std::string eventId =
                task.attempt_id()
                + ":accepted";


            accepted->set_task_id(
                task.task_id()
            );

            accepted->set_attempt_id(
                task.attempt_id()
            );

            accepted->set_event_id(
                eventId
            );

            accepted->set_session_id(
                sessionId
            );


            eventSender->enqueue(
                eventId,
                std::move(message)
            );
        },


        // ====================================================
        // Task completed
        // ====================================================

        [eventSender, sessionId](
            const forge::v1::TaskAssignment& task,
            const ProcessResult& result)
        {
            std::cout << "\n";

            std::cout
                << "=== TASK FINISHED ===\n";

            std::cout
                << "Task ID: "
                << task.task_id()
                << "\n";

            std::cout
                << "Exit code: "
                << result.exitCode
                << "\n";


            if (!result.stdoutOutput.empty())
            {
                std::cout
                    << "stdout:\n"
                    << result.stdoutOutput;

                if (
                    result.stdoutOutput.back()
                        != '\n'
                )
                {
                    std::cout << "\n";
                }
            }


            if (!result.stderrOutput.empty())
            {
                std::cout
                    << "stderr:\n"
                    << result.stderrOutput;

                if (
                    result.stderrOutput.back()
                        != '\n'
                )
                {
                    std::cout << "\n";
                }
            }


            std::cout
                << "=====================\n";


            forge::v1::WorkerMessage message;

            auto* taskResult =
                message.mutable_task_result();


            /*
             * Stable deterministic ID for this
             * physical attempt's final result.
             */
            const std::string eventId =
                task.attempt_id()
                + ":result";


            taskResult->set_task_id(
                task.task_id()
            );

            taskResult->set_attempt_id(
                task.attempt_id()
            );

            taskResult->set_exit_code(
                result.exitCode
            );

            taskResult->set_stdout(
                result.stdoutOutput
            );

            taskResult->set_stderr(
                result.stderrOutput
            );

            taskResult->set_success(
                result.exitCode == 0
            );

            taskResult->set_cancelled(
                result.cancelled
            );

            taskResult->set_event_id(
                eventId
            );

            taskResult->set_session_id(
                sessionId
            );


            eventSender->enqueue(
                eventId,
                std::move(message)
            );
        }
    );


    // ========================================================
    // Controller connection manager
    // ========================================================

    /*
     * Registration and the command stream are ephemeral.
     *
     * If the stream disappears, the worker keeps running,
     * retries registration, creates another stream, and
     * ReliableEventSender replays anything not yet ACKed.
     */
    std::thread connectionThread(

        [
            channel,
            eventSender,
            workerId,
            sessionId,
            hostname,
            cpuCores,
            totalMemoryBytes,
            operatingSystem,
            &executorPool
        ]()
        {
            while (true)
            {
                auto stub =
                    forge::v1::ForgeController
                        ::NewStub(
                            channel
                        );


                // ============================================
                // Register worker
                // ============================================

                forge::v1::RegisterWorkerRequest
                    registerRequest;


                registerRequest.set_worker_id(
                    workerId
                );

                registerRequest.set_session_id(
                    sessionId
                );

                registerRequest.set_hostname(
                    hostname
                );

                registerRequest.set_cpu_cores(
                    cpuCores
                );

                registerRequest.set_memory_bytes(
                    totalMemoryBytes
                );

                registerRequest.set_operating_system(
                    operatingSystem
                );


                forge::v1::RegisterWorkerResponse
                    registerResponse;

                grpc::ClientContext
                    registerContext;


                registerContext.set_deadline(
                    std::chrono::system_clock::now()
                    +
                    std::chrono::seconds(3)
                );


                grpc::Status registerStatus =
                    stub->RegisterWorker(
                        &registerContext,
                        registerRequest,
                        &registerResponse
                    );


                if (!registerStatus.ok()
                        || !registerResponse.accepted())
                {
                    std::cerr
                        << "[connection] registration failed; "
                        << "retrying in 2 seconds";


                    if (!registerStatus.ok())
                    {
                        std::cerr
                            << ": "
                            << registerStatus
                                .error_message();
                    }


                    std::cerr << "\n";


                    std::this_thread::sleep_for(
                        std::chrono::seconds(2)
                    );

                    continue;
                }


                std::cout
                    << "\nController response:\n"
                    << registerResponse.message()
                    << "\n";


                // ============================================
                // Open command stream
                // ============================================

                grpc::ClientContext
                    streamContext;


                auto streamUnique =
                    stub->ConnectWorker(
                        &streamContext
                    );


                if (!streamUnique)
                {
                    std::cerr
                        << "[connection] failed to create "
                        << "command stream\n";


                    std::this_thread::sleep_for(
                        std::chrono::seconds(2)
                    );

                    continue;
                }


                std::shared_ptr<CommandStream>
                    commandStream(
                        std::move(
                            streamUnique
                        )
                    );


                // ============================================
                // WorkerHello
                // ============================================

                forge::v1::WorkerMessage
                    helloMessage;


                auto* hello =
                    helloMessage.mutable_hello();


                hello->set_worker_id(
                    workerId
                );

                hello->set_session_id(
                    sessionId
                );

                hello->set_hostname(
                    hostname
                );

                hello->set_cpu_cores(
                    cpuCores
                );

                hello->set_memory_bytes(
                    totalMemoryBytes
                );

                hello->set_operating_system(
                    operatingSystem
                );


                if (!commandStream->Write(
                        helloMessage))
                {
                    std::cerr
                        << "[connection] failed to send "
                        << "WorkerHello\n";


                    commandStream->WritesDone();

                    commandStream->Finish();


                    std::this_thread::sleep_for(
                        std::chrono::seconds(2)
                    );

                    continue;
                }


                /*
                 * This makes the stream current and
                 * automatically replays anything still
                 * waiting for an ACK.
                 */
                eventSender->setStream(
                    commandStream
                );


                std::cout
                    << "Command stream connected."
                    << " Pending events="
                    << eventSender->pendingCount()
                    << "\n";


                // ============================================
                // Read controller commands + event ACKs
                // ============================================

                forge::v1::ControllerMessage
                    message;


                while (commandStream->Read(
                        &message))
                {
                    handleControllerMessage(
                        message,
                        executorPool,
                        *eventSender
                    );
                }


                // ============================================
                // Stream lost
                // ============================================

                eventSender->clearStream(
                    commandStream
                );


                commandStream->WritesDone();


                grpc::Status streamStatus =
                    commandStream->Finish();


                std::cerr
                    << "Controller command stream closed";


                if (!streamStatus.ok())
                {
                    std::cerr
                        << ": "
                        << streamStatus
                            .error_message();
                }


                std::cerr
                    << "\n[connection] "
                    << eventSender->pendingCount()
                    << " event(s) pending; "
                    << "reconnecting in 2 seconds\n";


                std::this_thread::sleep_for(
                    std::chrono::seconds(2)
                );
            }
        }
    );


    connectionThread.detach();


    // ========================================================
    // Heartbeats
    // ========================================================

    /*
     * Heartbeats remain ordinary unary RPCs.
     *
     * They are telemetry rather than durable state changes,
     * so they do not need the reliable event outbox.
     */
    auto heartbeatStub =
        forge::v1::ForgeController
            ::NewStub(
                channel
            );


    CpuTimes previousCpuTimes =
        readCpuTimes();


    while (true)
    {
        std::this_thread::sleep_for(
            std::chrono::seconds(5)
        );


        const CpuTimes currentCpuTimes =
            readCpuTimes();


        const double cpuUsage =
            calculateCpuUsage(
                previousCpuTimes,
                currentCpuTimes
            );


        previousCpuTimes =
            currentCpuTimes;


        const uint64_t memoryUsed =
            getMemoryUsedBytes();


        forge::v1::HeartbeatRequest
            heartbeat;


        heartbeat.set_worker_id(
            workerId
        );

        heartbeat.set_session_id(
            sessionId
        );

        heartbeat.set_cpu_usage_percent(
            cpuUsage
        );

        heartbeat.set_memory_used_bytes(
            memoryUsed
        );

        heartbeat.set_running_tasks(
            static_cast<uint32_t>(
                executorPool
                    .runningTaskCount()
            )
        );


        // Probe the local login; only availability and configured slots leave this device.
        if (const char* runner = std::getenv("FORGE_CODEX_RUNNER")) {
            auto probe = executeProcess("python3", {runner, "probe"}, 5, nullptr);
            if (probe.exitCode == 0) {
                try {
                    heartbeat.set_codex_slots(std::min(4, std::max(0,
                        std::stoi(probe.stdoutOutput))));
                    std::istringstream lines(probe.stdoutOutput);
                    std::string line;
                    std::getline(lines, line); // Slots occupy the first line.
                    while (std::getline(lines, line)) {
                        std::istringstream fields(line);
                        std::string taskId, attemptId, phase;
                        long long updatedAt;
                        if (fields >> taskId >> attemptId >> phase >> updatedAt) {
                            auto* activity = heartbeat.add_codex_activity();
                            activity->set_task_id(taskId);
                            activity->set_attempt_id(attemptId);
                            activity->set_phase(phase);
                            activity->set_updated_at_unix_ms(updatedAt);
                        }
                    }
                } catch (...) { /* Fail closed. */ }
            }
        }

        forge::v1::HeartbeatResponse
            heartbeatResponse;

        grpc::ClientContext
            heartbeatContext;


        heartbeatContext.set_deadline(
            std::chrono::system_clock::now()
            +
            std::chrono::seconds(2)
        );


        grpc::Status heartbeatStatus =
            heartbeatStub->Heartbeat(
                &heartbeatContext,
                heartbeat,
                &heartbeatResponse
            );


        if (heartbeatStatus.ok()
                && heartbeatResponse.accepted())
        {
            const double memoryGb =
                static_cast<double>(
                    memoryUsed
                )
                / 1024.0
                / 1024.0
                / 1024.0;


            std::cout
                << std::fixed
                << std::setprecision(1)
                << "[heartbeat] CPU="
                << cpuUsage
                << "% RAM="
                << memoryGb
                << " GB TASKS="
                << executorPool
                    .runningTaskCount()
                << " OUTBOX="
                << eventSender
                    ->pendingCount()
                << "\n";
        }
        else
        {
            std::cerr
                << "[heartbeat] controller unavailable";


            if (!heartbeatStatus.ok())
            {
                std::cerr
                    << ": "
                    << heartbeatStatus
                        .error_message();
            }
            else
            {
                std::cerr
                    << ": worker not registered";
            }


            std::cerr << "\n";
        }
    }


    return 0;
}
