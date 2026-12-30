package com.springclaw.testsupport;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 换栈护栏的基线工具:把升级前的真实现状写进 {@code src/test/resources/upgrade-baseline/},升级后逐条比对。
 * {@code -Dspringclaw.baseline.record=true} 是记录模式(写基线文件并通过),不加是比对模式(缺文件或内容不同即失败);
 * {@code -Dspringclaw.baseline.dir=<子目录>} 指定读写根目录下的哪个子目录,不给就是根目录。
 */
public final class UpgradeBaseline {

    public static final String RECORD_PROPERTY = "springclaw.baseline.record";

    private static final String DIRECTORY_PROPERTY = "springclaw.baseline.dir";
    private static final String JSON_SUFFIX = ".json";
    private static final Path TEST_RESOURCES =
            Path.of(System.getProperty("user.dir"), "src", "test", "resources");

    private UpgradeBaseline() {
    }

    /** 对象键递归排序、紧凑输出;数字统一成去尾零的十进制。 */
    public static String canonicalJson(String json) {
        StringBuilder out = new StringBuilder();
        try {
            ObjectMapper mapper = newMapper();
            appendCanonical(mapper, parse(mapper, json), out);
        } catch (IOException e) {
            throw new UncheckedIOException("不是合法 JSON: " + json, e);
        }
        return out.toString();
    }

    public static String canonicalJson(Object value) {
        try {
            ObjectMapper mapper = newMapper();
            return canonicalJson(writeValueAsString(mapper, value));
        } catch (IOException e) {
            throw new UncheckedIOException("对象序列化失败: " + value, e);
        }
    }

    /** 只留结构:对象→各键的形状,数组→首元素的形状(空数组→[]),字符串→"string",数字→"number",布尔→"boolean",null→null。 */
    public static String shapeJson(String json) {
        StringBuilder out = new StringBuilder();
        try {
            ObjectMapper mapper = newMapper();
            appendShape(mapper, parse(mapper, json), out);
        } catch (IOException e) {
            throw new UncheckedIOException("不是合法 JSON: " + json, e);
        }
        return out.toString();
    }

    public static String baselineResource(String directory, String name) {
        Path file = baselineFile(directory, name);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("基线文件不存在: " + file.toAbsolutePath());
        }
        return read(file);
    }

    public static List<String> baselineNames(String directory) {
        Path dir = baselineRoot().resolve(directory);
        if (!Files.isDirectory(dir)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.map(path -> path.getFileName().toString())
                    .filter(fileName -> fileName.endsWith(JSON_SUFFIX))
                    .map(fileName -> fileName.substring(0, fileName.length() - JSON_SUFFIX.length()))
                    .sorted()
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 与注入到生产代码的 mapper 开关一致:Boot 的 JacksonAutoConfiguration 比裸构建器多关了把日期与时长写成时间戳这两个开关。 */
    public static ObjectMapper newMapper() {
        return Jackson2ObjectMapperBuilder.json()
                .featuresToDisable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS,
                        SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
                .build();
    }

    public static void assertEqualsToBaseline(String name, String actual) {
        Path file = baselineFile(directory(), name);
        if (Boolean.parseBoolean(System.getProperty(RECORD_PROPERTY))) {
            write(file, actual);
            return;
        }
        if (!Files.isRegularFile(file)) {
            throw new AssertionError(
                    "缺基线文件 " + file.toAbsolutePath() + ";在旧栈上用 -D" + RECORD_PROPERTY + "=true 记录");
        }
        String expected = read(file);
        if (!expected.equals(actual)) {
            throw new AssertionError(
                    "与基线不一致:" + file + "\n--- 基线 ---\n" + expected + "\n--- 实际 ---\n" + actual);
        }
    }

    public static void assertShapeEqualsToBaseline(String name, String json) {
        assertEqualsToBaseline(name, shapeJson(json));
    }

    // 遍历与序列化的私有方法都声明 throws IOException,只为在 Jackson 2(受检异常)与 Jackson 3(非受检异常)下都能原样编译

    private static JsonNode parse(ObjectMapper mapper, String json) throws IOException {
        return mapper.readTree(json);
    }

    private static String writeValueAsString(ObjectMapper mapper, Object value) throws IOException {
        return mapper.writeValueAsString(value);
    }

    private static void appendCanonical(ObjectMapper mapper, JsonNode node, StringBuilder out) throws IOException {
        if (node.isObject()) {
            out.append('{');
            List<Map.Entry<String, JsonNode>> entries = sortedEntries(node);
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(writeValueAsString(mapper, entries.get(i).getKey())).append(':');
                appendCanonical(mapper, entries.get(i).getValue(), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            for (int i = 0; i < node.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                appendCanonical(mapper, node.get(i), out);
            }
            out.append(']');
        } else if (node.isTextual()) {
            out.append(writeValueAsString(mapper, node.textValue()));
        } else if (node.isNumber()) {
            out.append(node.decimalValue().stripTrailingZeros().toPlainString());
        } else if (node.isBoolean()) {
            out.append(node.booleanValue());
        } else if (node.isNull()) {
            out.append("null");
        } else {
            throw new IllegalStateException("不支持的 JSON 节点类型: " + node.getClass().getSimpleName());
        }
    }

    private static void appendShape(ObjectMapper mapper, JsonNode node, StringBuilder out) throws IOException {
        if (node.isObject()) {
            out.append('{');
            List<Map.Entry<String, JsonNode>> entries = sortedEntries(node);
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(writeValueAsString(mapper, entries.get(i).getKey())).append(':');
                appendShape(mapper, entries.get(i).getValue(), out);
            }
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            if (node.size() > 0) {
                appendShape(mapper, node.get(0), out);
            }
            out.append(']');
        } else if (node.isTextual()) {
            out.append("\"string\"");
        } else if (node.isNumber()) {
            out.append("\"number\"");
        } else if (node.isBoolean()) {
            out.append("\"boolean\"");
        } else if (node.isNull()) {
            out.append("null");
        } else {
            throw new IllegalStateException("不支持的 JSON 节点类型: " + node.getClass().getSimpleName());
        }
    }

    private static List<Map.Entry<String, JsonNode>> sortedEntries(JsonNode node) {
        List<Map.Entry<String, JsonNode>> entries = new ArrayList<>(node.properties());
        entries.sort(Map.Entry.comparingByKey());
        return entries;
    }

    private static Path baselineFile(String directory, String name) {
        return baselineRoot().resolve(directory).resolve(name + JSON_SUFFIX);
    }

    private static Path baselineRoot() {
        if (!Files.isDirectory(TEST_RESOURCES)) {
            throw new IllegalStateException(
                    "请在项目根目录下运行测试:在 " + TEST_RESOURCES + " 下找不到测试资源目录");
        }
        return TEST_RESOURCES.resolve("upgrade-baseline");
    }

    private static String directory() {
        return System.getProperty(DIRECTORY_PROPERTY, "");
    }

    private static void write(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, content + "\n", StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static String read(Path file) {
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            return content.endsWith("\n") ? content.substring(0, content.length() - 1) : content;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
