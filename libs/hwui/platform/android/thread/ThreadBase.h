/*
 * Copyright (C) 2017 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#ifndef HWUI_THREADBASE_H
#define HWUI_THREADBASE_H

#include <sys/timerfd.h>
#include <unistd.h>
#include <utils/Looper.h>
#include <utils/Thread.h>

#include <algorithm>
#include <cerrno>
#include <cstdint>
#include <limits>

#include "thread/WorkQueue.h"
#include "utils/Macros.h"

namespace android::uirenderer {

class ThreadBase : public Thread {
    PREVENT_COPY_AND_ASSIGN(ThreadBase);

public:
    ThreadBase()
            : Thread(false)
            , mLooper(new Looper(false))
            , mQueue([this]() { mLooper->wake(); }, mLock) {
        mTimerFd = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
        LOG_ALWAYS_FATAL_IF(mTimerFd < 0, "Failed to create RenderThread timerfd: %d", errno);
        mLooper->addFd(mTimerFd, 0, Looper::EVENT_INPUT, timerCallback, this);
    }

    ~ThreadBase() override {
        if (mTimerFd >= 0) {
            mLooper->removeFd(mTimerFd);
            close(mTimerFd);
            mTimerFd = -1;
        }
    }

    WorkQueue& queue() { return mQueue; }

    void requestExit() {
        Thread::requestExit();
        mLooper->wake();
    }

    void start(const char* name = "ThreadBase") { Thread::run(name); }

    void join() { Thread::join(); }

    bool isRunning() const { return Thread::isRunning(); }

protected:
    void waitForWork() {
        nsecs_t nextWakeup;
        {
            std::unique_lock lock{mLock};
            nextWakeup = mQueue.nextWakeup(lock);
        }
        int timeout = -1;
        if (nextWakeup == std::numeric_limits<nsecs_t>::max()) {
            if (mArmedWakeup != std::numeric_limits<nsecs_t>::max()) {
                itimerspec spec{};
                if (timerfd_settime(mTimerFd, 0, &spec, nullptr) == 0) {
                    mArmedWakeup = std::numeric_limits<nsecs_t>::max();
                }
            }
        } else if (nextWakeup <= WorkQueue::clock::now()) {
            timeout = 0;
        } else if (nextWakeup != mArmedWakeup) {
            itimerspec spec{};
            spec.it_value.tv_sec = static_cast<time_t>(nextWakeup / 1000000000LL);
            spec.it_value.tv_nsec = static_cast<long>(nextWakeup % 1000000000LL);
            if (spec.it_value.tv_sec == 0 && spec.it_value.tv_nsec == 0) {
                spec.it_value.tv_nsec = 1;
            }
            if (timerfd_settime(mTimerFd, TFD_TIMER_ABSTIME, &spec, nullptr) == 0) {
                mArmedWakeup = nextWakeup;
            }
        }
        int result = mLooper->pollOnce(timeout);
        LOG_ALWAYS_FATAL_IF(result == Looper::POLL_ERROR, "RenderThread Looper POLL_ERROR!");
    }

    void processQueue() { mQueue.process(); }

    virtual bool threadLoop() override {
        Looper::setForThread(mLooper);
        while (!exitPending()) {
            waitForWork();
            processQueue();
        }
        Looper::setForThread(nullptr);
        return false;
    }

    sp<Looper> mLooper;

private:
    static int timerCallback(int fd, int /*events*/, void* data) {
        uint64_t exp = 0;
        ssize_t n;
        do {
            n = read(fd, &exp, sizeof(exp));
        } while (n < 0 && errno == EINTR);
        auto* self = static_cast<ThreadBase*>(data);
        if (self) {
            self->mArmedWakeup = std::numeric_limits<nsecs_t>::max();
        }
        return 1;
    }

    WorkQueue mQueue;
    std::mutex mLock;
    int mTimerFd = -1;
    nsecs_t mArmedWakeup = std::numeric_limits<nsecs_t>::max();
};

}  // namespace android::uirenderer

#endif  // HWUI_THREADBASE_H
