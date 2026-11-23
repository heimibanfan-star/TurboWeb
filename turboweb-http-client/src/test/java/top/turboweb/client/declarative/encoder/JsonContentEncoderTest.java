package top.turboweb.client.declarative.encoder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import top.turboweb.client.declarative.parameter.MethodArgument;
import top.turboweb.http.core.annotation.binder.BeanJson;
import top.turboweb.serializer.JacksonJsonSerializer;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * JSON 内容编码器的用例：BeanJson 参数筛选、多参数按键合并与同名键覆盖、
 * 空态编码为空 JSON 对象、结果对象携带内容类型与字符集、null 入参拒绝。
 */
class JsonContentEncoderTest {

    private final JsonContentEncoder encoder = new JsonContentEncoder(new JacksonJsonSerializer());

    /**
     * 夹具用实体：属性名固定，序列化形态可预期。
     */
    static class UserBean {
        private final String name;
        private final Integer age;

        UserBean(String name, Integer age) {
            this.name = name;
            this.age = age;
        }

        public String getName() {
            return name;
        }

        public Integer getAge() {
            return age;
        }
    }

    /**
     * 夹具用实体：与 {@link UserBean} 属性完全不相交，用于多参数合并。
     */
    static class ExtraBean {
        private final String city;

        ExtraBean(String city) {
            this.city = city;
        }

        public String getCity() {
            return city;
        }
    }

    /**
     * 夹具方法声明：按方法名反射取参数元信息，与实参配对构造 MethodArgument 数组。
     */
    interface SampleMethods {
        void single(@BeanJson UserBean bean);

        void duplicated(@BeanJson UserBean first, @BeanJson UserBean second);

        void merged(@BeanJson UserBean bean, @BeanJson ExtraBean extra);

        void mixed(String plain, @BeanJson UserBean bean, int count);

        void none(String plain, int count);

        void nullableArgument(@BeanJson UserBean bean, @BeanJson ExtraBean extra);

        void nullableProperty(@BeanJson UserBean bean);
    }

    /**
     * 按方法名取夹具方法参数并与实参按位配对。
     */
    private static MethodArgument[] arguments(String methodName, Object... values) throws NoSuchMethodException {
        Method method = Arrays.stream(SampleMethods.class.getDeclaredMethods())
                .filter(candidate -> candidate.getName().equals(methodName))
                .findFirst()
                .orElseThrow(() -> new NoSuchMethodException(methodName));
        Parameter[] parameters = method.getParameters();
        if (parameters.length != values.length) {
            throw new IllegalArgumentException("argument count mismatch for " + methodName);
        }
        MethodArgument[] methodArguments = new MethodArgument[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            methodArguments[i] = new MethodArgument(parameters[i], values[i]);
        }
        return methodArguments;
    }

    @Test
    @DisplayName("单个BeanJson参数序列化为JSON对象")
    void singleBeanArgumentIsSerialized() throws Exception {
        byte[] body = encoder.encode(
                arguments("single", new UserBean("tom", 18))).body();

        assertEquals("{\"name\":\"tom\",\"age\":18}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("多个BeanJson参数按键合并为单一JSON对象")
    void multipleBeanArgumentsAreMerged() throws Exception {
        byte[] body = encoder.encode(
                arguments("merged", new UserBean("tom", 18), new ExtraBean("hz"))).body();

        assertEquals("{\"name\":\"tom\",\"age\":18,\"city\":\"hz\"}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("同名键合并时后出现参数的取值覆盖先出现者")
    void duplicatedKeysAreOverriddenByLaterArgument() throws Exception {
        byte[] body = encoder.encode(
                arguments("duplicated", new UserBean("tom", 18), new UserBean("jack", 20))).body();

        assertEquals("{\"name\":\"jack\",\"age\":20}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("未标注BeanJson的参数不参与编码")
    void nonAnnotatedArgumentsAreExcluded() throws Exception {
        byte[] body = encoder.encode(
                arguments("mixed", "plain", new UserBean("tom", 18), 42)).body();

        assertEquals("{\"name\":\"tom\",\"age\":18}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("无BeanJson参数时编码为空JSON对象")
    void noBeanArgumentEncodesToEmptyJsonObject() throws Exception {
        byte[] body = encoder.encode(arguments("none", "plain", 42)).body();

        assertEquals("{}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("BeanJson参数取值为null时跳过不并入")
    void nullBeanArgumentIsSkipped() throws Exception {
        byte[] partial = encoder.encode(
                arguments("nullableArgument", null, new ExtraBean("hz"))).body();
        byte[] empty = encoder.encode(arguments("nullableArgument", null, null)).body();

        assertEquals("{\"city\":\"hz\"}", new String(partial, StandardCharsets.UTF_8));
        assertEquals("{}", new String(empty, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("实体属性取值为null时以null键值并入JSON")
    void nullablePropertyIsKeptAsNullValue() throws Exception {
        byte[] body = encoder.encode(
                arguments("nullableProperty", new UserBean("tom", null))).body();

        assertEquals("{\"name\":\"tom\",\"age\":null}", new String(body, StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("按传入字符集编码字节，内容类型携带同一字符集")
    void bodyIsEncodedWithGivenCharset() throws Exception {
        EncodedContent content = encoder.encode(
                arguments("single", new UserBean("汤姆", 18)), StandardCharsets.UTF_16);

        assertEquals("{\"name\":\"汤姆\",\"age\":18}", new String(content.body(), StandardCharsets.UTF_16));
        assertEquals(StandardCharsets.UTF_16, content.contentType().getCharset());
        assertEquals("application/json; charset=UTF-16", content.contentType().toString());
    }

    @Test
    @DisplayName("单参encode重载缺省按UTF-8编码")
    void oneArgumentEncodeDefaultsToUtf8() throws Exception {
        MethodArgument[] methodArguments = arguments("single", new UserBean("汤姆", 18));
        EncodedContent content = encoder.encode(methodArguments);

        assertArrayEquals(
                encoder.encode(methodArguments, StandardCharsets.UTF_8).body(),
                content.body());
        assertEquals(StandardCharsets.UTF_8, content.contentType().getCharset());
    }

    @Test
    @DisplayName("结果内容类型的MIME为application/json")
    void contentTypeIsApplicationJson() throws Exception {
        EncodedContent content = encoder.encode(arguments("single", new UserBean("tom", 18)));

        assertEquals("application/json", content.contentType().getMimeType());
        assertEquals("application/json; charset=UTF-8", content.contentType().toString());
    }

    @Test
    @DisplayName("序列化器、参数数组或字符集为null时被拒绝")
    void nullInputsAreRejected() throws Exception {
        assertThrows(NullPointerException.class, () -> new JsonContentEncoder(null));

        MethodArgument[] methodArguments = arguments("single", new UserBean("tom", 18));
        assertThrows(NullPointerException.class, () -> encoder.encode(null, StandardCharsets.UTF_8));
        assertThrows(NullPointerException.class, () -> encoder.encode(methodArguments, null));
        assertThrows(NullPointerException.class, () -> encoder.encode((MethodArgument[]) null));
        assertThrows(NullPointerException.class, () -> encoder.encode((MethodArgument[]) null, StandardCharsets.UTF_8));
    }
}
