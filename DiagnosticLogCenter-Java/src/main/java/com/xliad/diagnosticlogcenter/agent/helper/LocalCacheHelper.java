package com.xliad.diagnosticlogcenter.agent.helper;

import com.xliad.diagnosticlogcenter.grpc.LogDto;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.stream.Stream;

public class LocalCacheHelper {
    private String realSavePath;
    private static final String TRY_FILE_NAME = "try.txt";
    private static final Object WRITE_LOCK = new Object();

    // 单次补发读回上限，防止缓存文件过大时一次性读回内存导致 OOM；超限丢弃最旧的批次
    private static final int MAX_REPLAY_BYTES = 32 * 1024 * 1024; // 解码后日志字节上限 32MB
    private static final int MAX_REPLAY_LINES = 512;              // 单次最多补发 512 个批次
    private static final int MAX_LINE_CHARS = 16 * 1024 * 1024;   // 单行 Base64 字符上限（约 12MB 二进制）

    public LocalCacheHelper(String savePath) {
        boolean success = false;
        if (savePath != null && !savePath.isEmpty()) {
            success = trySavePath(savePath);
        }
        if (!success) {
            success = trySavePath(Paths.get(System.getProperty("user.dir"), "DlcCache").toString());
        }
        if (!success) {
            success = trySavePath("C:\\DlcCache");
        }
        if (!success) {
            success = trySavePath("/DlcCache");
        }
    }

    public LocalCacheHelper() {
        this(null);
    }

    private boolean trySavePath(String path) {
        try {
            Path dirPath = Paths.get(path);
            if (!Files.exists(dirPath)) {
                Files.createDirectories(dirPath);
            }
        } catch (Exception e) {
            return false;
        }

        Path filePath = Paths.get(path, TRY_FILE_NAME);
        synchronized (WRITE_LOCK) {
            try {
                // 尝试写入文件
                Files.write(filePath,
                        LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME).getBytes());
                // 尝试删除文件
                Files.deleteIfExists(filePath);
                if (Files.exists(filePath)) {
                    return false;
                }
                realSavePath = path;
                return true;
            } catch (Exception e) {
                System.out.println("Dlc在检查 " + path + " 位置是否可用时发生异常：" + e.getMessage());
                return false;
            }
        }
    }

    /**
     * 用 Protobuf 原生字节 + Base64 行存储，避免 Jackson 序列化 Protobuf LogDto 的自引用异常
     */
    public boolean writeLog(LogDto log) {
        if (realSavePath == null || realSavePath.isEmpty() || log == null) {
            return false;
        }

        String fileName = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd_HH")) + ".dlc";
        Path filePath = Paths.get(realSavePath, fileName);

        try {
            String line = Base64.getEncoder().encodeToString(log.toByteArray()) + System.lineSeparator();
            Files.write(filePath, line.getBytes(StandardCharsets.UTF_8),
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (Exception e) {
            System.out.println("DiagnosticLogCenter: failed to write local cache: " + e.getMessage());
            return false;
        }
    }

    public CacheResult peekClearLog() {
        if (realSavePath == null || realSavePath.isEmpty()) {
            return null;
        }

        try {
            Path dir = Paths.get(realSavePath);
            Optional<Path> oldestFile;
            try (Stream<Path> stream = Files.list(dir)) {
                oldestFile = stream
                        .filter(p -> p.toString().endsWith(".dlc"))
                        .min((p1, p2) -> {
                            try {
                                return Files.getLastModifiedTime(p1).compareTo(Files.getLastModifiedTime(p2));
                            } catch (IOException e) {
                                return 0;
                            }
                        });
            }

            if (oldestFile.isPresent()) {
                Path file = oldestFile.get();
                Deque<LogDto> keptLogs = new ArrayDeque<>();
                Deque<String> keptLines = new ArrayDeque<>();
                long keptBytes = 0;
                int overflowDropped = 0;

                // 流式逐行读取，坏行跳过，超限丢弃最旧的批次，只保留最新且在阈值内的内容
                try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        String trimmed = line.trim();
                        if (trimmed.isEmpty()) {
                            continue;
                        }
                        if (trimmed.length() > MAX_LINE_CHARS) {
                            System.out.println("DiagnosticLogCenter: skip oversized cache line in " + file.getFileName());
                            continue;
                        }
                        try {
                            byte[] bytes = Base64.getDecoder().decode(trimmed);
                            LogDto log = LogDto.parseFrom(bytes);
                            keptLogs.addLast(log);
                            keptLines.addLast(trimmed);
                            keptBytes += bytes.length;
                            while (keptBytes > MAX_REPLAY_BYTES || keptLogs.size() > MAX_REPLAY_LINES) {
                                LogDto removed = keptLogs.removeFirst();
                                keptLines.removeFirst();
                                keptBytes -= removed.getSerializedSize();
                                overflowDropped++;
                            }
                        } catch (Exception parseEx) {
                            // 兼容旧版 JSON 行或破损行：跳过单条，不阻塞整个文件
                            System.out.println("DiagnosticLogCenter: skip invalid cache line in "
                                    + file.getFileName() + ": " + parseEx.getMessage());
                        }
                    }
                }

                if (keptLogs.isEmpty()) {
                    // 无可补发内容（全坏行或超限），删除文件避免每轮卡住
                    try {
                        Files.deleteIfExists(file);
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                    return null;
                }

                final int droppedByLimit = overflowDropped;
                Runnable action = () -> {
                    try {
                        if (droppedByLimit > 0) {
                            // 还有未读回来的新行，写回文件留待下一轮，不删除
                            try (BufferedWriter writer = Files.newBufferedWriter(file, StandardCharsets.UTF_8,
                                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING)) {
                                for (String keptLine : keptLines) {
                                    writer.write(keptLine);
                                    writer.write(System.lineSeparator());
                                }
                            }
                            System.out.println("DiagnosticLogCenter: kept " + keptLines.size()
                                    + " cache lines for next round in " + file.getFileName());
                        } else {
                            Files.deleteIfExists(file);
                        }
                    } catch (IOException e) {
                        e.printStackTrace();
                    }
                };

                return new CacheResult(new ArrayList<>(keptLogs), action);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }

        return null;
    }

    public static class CacheResult {
        private final List<LogDto> logs;
        private final Runnable action;

        public CacheResult(List<LogDto> logs, Runnable action) {
            this.logs = logs;
            this.action = action;
        }

        public List<LogDto> getLogs() {
            return logs;
        }

        public Runnable getAction() {
            return action;
        }
    }
}
