package com.grader.service;

import com.grader.common.FlowCancelledException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 流程终止注册表：按「流程类型 + 任务 + 作用域」登记运行中的线程，
 * 终止时置取消标记并按需中断线程（大模型 HTTP 调用依赖线程中断退出）。
 */
@Service
public class FlowCancelService {

    public enum FlowType {
        PAPER_ANALYSIS,
        ORIENTATION,
        GRADING
    }

    /** 单个流程运行实例的取消标记与所属线程 */
    public static final class CancelToken {
        private final String key;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private volatile Thread thread;

        private CancelToken(String key) {
            this.key = key;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        private void markCancelled() {
            cancelled.set(true);
        }
    }

    private final ConcurrentHashMap<String, CancelToken> tokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    /**
     * 注册一个运行实例；作用域用于同一任务下区分多个并发作业组。
     */
    public CancelToken register(FlowType type, Long taskId, String scope) {
        String key = key(type, taskId, scope);
        CancelToken token = new CancelToken(key);
        token.thread = Thread.currentThread();
        tokens.put(key, token);
        return token;
    }

    public void unregister(CancelToken token) {
        if (token != null) {
            tokens.remove(token.key, token);
        }
    }

    public boolean isCancelled(CancelToken token) {
        return token == null || token.isCancelled();
    }

    public void checkCancelled(CancelToken token, String message) {
        if (token != null && token.isCancelled()) {
            throw new FlowCancelledException(message);
        }
    }

    /**
     * 终止某任务某类型下的全部运行实例。
     *
     * @param interrupt true 时中断工作线程（适用于阻塞在模型 HTTP 调用的流程）；
     *                  方向调整只置标记，由逐页循环自行退出，避免中断正在写文件/DB 的请求线程
     * @return 被标记的实例数
     */
    public int cancel(FlowType type, Long taskId, boolean interrupt) {
        String prefix = type.name() + ":" + taskId + ":";
        List<CancelToken> matched = new ArrayList<>();
        for (var entry : tokens.entrySet()) {
            if (entry.getKey().startsWith(prefix)) {
                matched.add(entry.getValue());
            }
        }
        for (CancelToken token : matched) {
            token.markCancelled();
            Thread thread = token.thread;
            if (interrupt && thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
            }
        }
        return matched.size();
    }

    /** 用于任务级状态变更与工作线程收尾写状态之间的互斥 */
    public Object lockFor(FlowType type, Long taskId) {
        return locks.computeIfAbsent(type.name() + ":" + taskId, k -> new Object());
    }

    private static String key(FlowType type, Long taskId, String scope) {
        return type.name() + ":" + taskId + ":" + (scope == null ? "" : scope);
    }
}
