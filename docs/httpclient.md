# HTTP 客户端

`turboweb-http-client` 是 TurboWeb 提供的 HTTP 客户端模块，基于 reactor-netty 实现，与 `turboweb-http-server` 没有依赖关系，可以单独引入到任意 Java 应用中使用。

模块提供两个使用层次：

- **传输引擎 + rest 门面**：`ReactiveHttpClientEngine` 负责连接、收发与超时，`RestHttpClient` 在其上提供 GET / POST / PUT / DELETE / PATCH 的便捷入口，请求选项统一承载查询参数、请求头与请求体，响应包装为 `ClientResult` 按需解码。这是本模块推荐的使用方式。
- **声明式客户端**：以接口 + 注解声明远程调用，由 ByteBuddy 生成代理实现。**该能力仍处实验阶段，接口与语义都可能再变，不推荐在生产环境使用**，详见[第 9 节](#9-声明式客户端实验阶段)。

> 声明式客户端（`top.turboweb.client.declarative` 包）为实验特性：当前没有稳定的兼容性承诺，分片响应、连接复用边界等场景缺少配套验证，遇到问题优先改用 rest 门面或 `java.net.http.HttpClient`。生产环境请不要依赖该包。

## 1. 引入依赖

模块按需引入，只调用第三方 HTTP 接口时无需引入任何服务端模块：

Gradle（Kotlin DSL）：

```kotlin
dependencies {
    implementation("io.gitee.turboweb:turboweb-http-client:$turbowebVersion")
}
```

Maven：

```xml
<dependency>
    <groupId>io.gitee.turboweb</groupId>
    <artifactId>turboweb-http-client</artifactId>
    <version>${turboweb.version}</version>
</dependency>
```

依赖关系：

- `turboweb-http-core` 随模块以 `api` 传递，消息契约（`ByteRequestMessage`、`ByteResponseMessage`、`Headers`、`StatusLine`）直接可用；
- `turboweb-serializer` 随模块以 `api` 传递，默认 JSON 实现为 `JacksonJsonSerializer`；
- reactor-netty 随模块以 `api` 传递，netty 版本由仓库统一的 BOM 锁定，不会与仓库其他模块产生版本冲突；
- ByteBuddy 只在模块内部实现，不向使用方暴露。

## 2. 分层与核心契约

| 类型 | 角色 |
| --- | --- |
| `HttpClientEngine` | 传输契约：字节进、字节出，不裁状态码，只认传输是否完成 |
| `ReactiveHttpClientEngine` | 基于 reactor-netty 的引擎实现，持有连接池与事件循环组 |
| `ReactiveClientConfig` | 不可变传输配置，引擎建造时整份传入 |
| `RestHttpClient` | rest 门面，负责选项装配、地址拼接与结果包装 |
| `ClientResult` | 响应结果，按字节、文本或 JSON 对象形态取出 |
| `HttpClientInterceptor` | 请求上线前的拦截点，只挂请求侧，响应侧不设拦截 |

引擎只回答"传输是否成功"：非 2xx 响应同样正常构造消息返回，状态码由调用方裁决。请求体的编码（表单、JSON 等）也不属于引擎职责，rest 门面把选项装配为现成的字节数组再交给引擎。

## 3. 传输配置

`ReactiveClientConfig` 是建造期一次定型的不可变配置，字段全部 `final`，构建后可安全共享：

```java
ReactiveClientConfig config = ReactiveClientConfig.builder()
        .maxConnections(200)
        .connectTimeout(Duration.ofSeconds(3))
        .responseTimeout(Duration.ofSeconds(20))
        .eventLoopCount(2)
        .compression(true)
        .build();
```

| 配置项 | 说明 | 缺省值 |
| --- | --- | --- |
| `maxConnections(int)` | 连接池最大连接数，必须大于 0 | `500` |
| `pendingAcquireMaxCount(int)` | 连接池排队获取的最大等待数 | `maxConnections` 的两倍 |
| `pendingAcquireTimeout(Duration)` | 排队获取连接的超时 | 45 秒 |
| `maxIdleTime(Duration)` | 连接空闲回收阈值，`null` 表示不按空闲回收 | `null` |
| `maxLifeTime(Duration)` | 连接存活上限，`null` 表示不按存活回收 | `null` |
| `connectTimeout(Duration)` | 建立连接的超时 | 10 秒 |
| `responseTimeout(Duration)` | 响应接收超时，`null` 表示不设限 | 30 秒 |
| `eventLoopCount(int)` | 引擎自建事件循环组的线程数，必须大于 0 | `1` |
| `compression(boolean)` | 是否对响应启用解压 | `false` |
| `followRedirect(boolean)` | 是否自动跟随重定向 | `false` |
| `wiretap(boolean)` | 是否开启网络事件级日志（调试用，开销较大） | `false` |
| `connectionProvider(ConnectionProvider)` | 透传 reactor-netty 连接池，透传后池数值参数不再生效 | 由引擎按数值参数自建 |
| `sslProvider(SslProvider)` | 透传 TLS 配置 | 使用 reactor-netty 缺省 |
| `proxyOptions(Consumer<ProxyProvider.TypeSpec>)` | 透传代理配置回调 | 不使用代理 |

除 `responseTimeout`、`maxIdleTime`、`maxLifeTime` 外，时长参数都必须为正数；`maxConnections` 与 `eventLoopCount` 必须大于 0，违反时构建直接抛出 `IllegalArgumentException`。`build()` 可重复调用，每次产出互不影响的配置实例。

## 4. 建造引擎

引擎建造只做两件事：送入传输配置、登记请求拦截器。

```java
import top.turboweb.client.core.ReactiveClientConfig;
import top.turboweb.client.core.ReactiveHttpClientEngine;

ReactiveClientConfig config = ReactiveClientConfig.builder()
        .maxConnections(100)
        .build();

ReactiveHttpClientEngine engine = ReactiveHttpClientEngine.builder()
        .config(config)
        .build();
```

- 未调用 `config(...)` 时按缺省配置建造；
- 事件循环组恒由引擎按 `eventLoopCount` 自建自管；
- 连接池未透传时按数值参数内部装配，透传时直接使用外部实例；
- 拦截器按注册顺序累积，构建时定型为不可修改列表。

引擎是重对象，应在应用内共享复用，不要每次请求新建。使用完毕调用 `close()` 释放资源，规则见[第 8 节](#8-线程模型与资源管理)。

## 5. rest 门面

`RestHttpClient` 在引擎之上补齐三件事：请求基础地址拼接、请求选项装配、响应结果包装。它自身没有可变状态，可以多线程共用。

### 5.1 装配客户端

```java
import top.turboweb.client.rest.RestHttpClient;

RestHttpClient client = RestHttpClient.builder()
        .engine(engine)              // 必填
        .baseUrl("https://api.example.com/v1")
        .jsonSerializer(new JacksonJsonSerializer())  // 可选，缺省即 Jackson
        .build();
```

| 建造者方法 | 说明 |
| --- | --- |
| `engine(HttpClientEngine)` | 传输引擎，必填；未设置时 `build()` 抛 `IllegalStateException` |
| `baseUrl(String)` | 请求基础地址，可为 `null` 或空串表示不拼接 |
| `jsonSerializer(JsonSerializer)` | JSON 序列化器，未设置时取 `JacksonJsonSerializer` |
| `assembler(Class<O>, RequestAssembler<O>)` | 登记自定义请求选项类型与装配器的映射 |

基础地址的归一与拼接规则：

- `baseUrl` 的所有尾部斜杠在构建时剥除；
- 请求路径为空串或单个 `/` 时直接使用 `baseUrl`；
- 请求路径以 `/` 开头时直接拼接，否则补一个 `/` 再拼接；
- 未设置 `baseUrl` 时路径原样交给引擎，**必须是绝对地址**（协议 + 主机），否则引擎拒绝。

### 5.2 请求选项

请求选项承载一次调用中除请求方式与路径之外的全部内容：查询参数、请求头与可选的请求体。

| 选项类型 | 请求体 | 装配结果 |
| --- | --- | --- |
| `RequestOptions` | 无 | 请求体为空字节数组 |
| `FormRequestOptions` | 表单字段 | `application/x-www-form-urlencoded` 或 `multipart/form-data` |
| `JsonRequestOptions` | 任意待序列化对象 | `application/json; charset=...` |

三类选项都继承 `AbstractRequestOptions`，查询参数与请求头的方法一致：

```java
import top.turboweb.client.rest.options.RequestOptions;

RequestOptions options = new RequestOptions()
        .queryParam("page", "1")
        .queryParam("size", "20")
        .addHeader("X-Trace-Id", "abc-123");
```

| 方法 | 说明 |
| --- | --- |
| `queryParam(name, value)` | 添加查询参数，同名后写覆盖先写，条目按参数名首次出现的位置排列 |
| `queryParams(Map)` | 批量添加，全部条目校验通过后才写入 |
| `header(name, values...)` | 覆盖同名头的全部取值；空数组只删除同名头 |
| `addHeader(name, values...)` | 追加同名头取值，保持头名首现原文 |
| `queryParams()` | 查询参数快照（不可变映射） |
| `headers()` | 请求头快照（深拷贝） |

`JsonRequestOptions` 额外携带请求体与编码字符集：

```java
JsonRequestOptions options = new JsonRequestOptions(order)
        .charset(StandardCharsets.UTF_8)   // 缺省即 UTF-8
        .queryParam("dryRun", "false");
```

`FormRequestOptions` 额外收存表单字段：

```java
FormRequestOptions form = new FormRequestOptions()
        .text("name", "张三")
        .text("note", "a=b")
        .binary("avatar", bytes, "image/png");
```

- `text(name, value)` 等价于 `addField(new TextField(name, value))`；
- `binary(name, bytes, fileType)` 等价于 `addField(new BinaryField(name, bytes, fileType))`，`fileType` 是 MIME 类型原文。

### 5.3 请求装配规则

发送侧按请求选项的**运行时类精确择取**装配器：只命中登记表中类型完全一致的一项，不沿父类链路回落，未登记的类型直接抛 `IllegalArgumentException`。以 `RequestOptions` 为父类派生的子类，必须自行登记装配器才能使用。

装配的通用步骤：

1. 校验选项类型与装配器关注的类型一致，不符时拒绝；
2. 合并查询参数：选项没有查询参数时请求目标原文不动；有参数时经 `URIBuilder` 重建查询串——目标原有参数按原顺序保留，与选项同名的参数先移除再以选项取值追加到查询尾部，选项新增参数按添加顺序追加，参数名与取值做百分号转义；目标原文无法按 URI 语法解析时抛 `IllegalArgumentException`；
3. 产出请求体与 Content-Type（若有）；
4. 把选项的请求头逐条并入消息，同名多值保持顺序。

请求方式与请求体不绑定：GET、DELETE 同样可以携带请求体，是否接受由服务端裁决。

**JSON 选项**：请求体对象交 JSON 序列化器序列化为文本，再按选项字符集编码为字节；Content-Type 恒为 `application/json; charset=<编码字符集>`，与请求体字节同源派生。选项自行声明 `Content-Type` 时装配拒绝（两者无法保证一致）。

**表单选项**：

- 不存在二进制字段时按 `application/x-www-form-urlencoded; charset=UTF-8` 产出：字段名与取值按 UTF-8 做 URL 转义（空格记为 `+`），条目以 `&` 衔接，按添加顺序排列，同名字段各自保留，无字段时请求体为空字节数组；
- 存在任一二进制字段时整份按 `multipart/form-data` 产出，全部字段作为部件：文本部件携带 `Content-Type: text/plain; charset=UTF-8` 与 `Content-Transfer-Encoding: 8bit`，取值按 UTF-8 原文写入；二进制部件携带字段文件类型原文与 `Content-Transfer-Encoding: binary`，内容按原始字节写入；边界串每次装配随机生成；
- 字段名与文件类型必须只含 ASCII 可打印字符（空格至 `~`），含控制字符、`DEL` 或非 ASCII 时拒绝；
- 选项自行声明 `Content-Type` 时装配拒绝。

### 5.4 发送与读取响应

五族便捷方法与通用入口都返回 `ClientResult`：

```java
ClientResult result = client.get("/users/1");

int status = result.response().statusLine().code();   // 状态码裁决在这里
if (status == 200) {
    User user = result.json(User.class);
}
```

```java
ClientResult created = client.post("/users", new JsonRequestOptions(user));
ClientResult updated = client.put("/users/1", new JsonRequestOptions(user));
ClientResult patched = client.patch("/users/1", new RequestOptions().queryParam("field", "name"));
ClientResult removed = client.delete("/users/1");
```

五族方法只覆盖常用请求方式，HEAD、OPTIONS、TRACE 等其余方式经通用入口 `request(path, method, options)` 发起。

`ClientResult` 的读取方法：

| 方法 | 说明 |
| --- | --- |
| `response()` | 原始响应消息，状态行、响应头与响应体原样保留 |
| `bytes()` | 响应体字节数组 |
| `string()` / `string(Charset)` | 响应体解码为文本 |
| `json(Class<T>)` / `json(Class<T>, Charset)` | 响应体反序列化为 JSON 对象，响应体为空时返回 `null` |

文本与 JSON 解码的字符集取用优先级：调用方传入的字符集最高；传入 `null` 时取响应头 `Content-Type` 声明的字符集；未声明或解析不出字符集时按 UTF-8。

非 2xx 响应不抛异常，`ClientResult` 照常返回；只有连接失败、发送失败、响应接收失败、超时与等待终态时被中断才由引擎抛出 `ClientTransportException`。

### 5.5 自定义请求选项与装配器

需要承载新的请求体形态时，组合一对类型：选项类继承 `AbstractRequestOptions`，装配器实现 `RequestAssembler`。装配器通常继承 `AbstractRequestAssembler`，只实现 `doAssemble` 与 `focusedOptionsClass`，判空、类型校验、查询参数合并与请求头并入由基类完成：

```java
public class XmlRequestOptions extends AbstractRequestOptions<XmlRequestOptions> {

    private final String xml;

    public XmlRequestOptions(String xml) {
        this.xml = Objects.requireNonNull(xml);
    }

    public String xml() {
        return xml;
    }
}

public class XmlRequestAssembler extends AbstractRequestAssembler<XmlRequestOptions> {

    @Override
    protected ByteRequestMessage doAssemble(RequestTarget target, HttpRequestMethod method,
                                            XmlRequestOptions options, JsonSerializer serializer) {
        ByteRequestMessage message = new ByteRequestMessage(
                new RequestLine(method, target), options.xml().getBytes(StandardCharsets.UTF_8));
        message.headers().set("Content-Type", "application/xml; charset=UTF-8");
        return message;
    }

    @Override
    public Class<XmlRequestOptions> focusedOptionsClass() {
        return XmlRequestOptions.class;
    }
}
```

登记时选项类型与装配器的关注类型由同一类型参数绑定，不一致编译期即失败：

```java
RestHttpClient client = RestHttpClient.builder()
        .engine(engine)
        .baseUrl("https://api.example.com")
        .assembler(XmlRequestOptions.class, new XmlRequestAssembler())
        .build();
```

内置登记表已含的选项类型（`RequestOptions`、`FormRequestOptions`、`JsonRequestOptions`）不得重复登记，重复会抛 `IllegalArgumentException`；自定义登记表内同一类型重复登记以最后一次为准。

## 6. 流式请求

响应体较大或需要边收边处理时，绕过 rest 门面直接使用引擎的流式入口。回调对象实现 `StreamHandler`：

```java
import top.turboweb.client.core.StreamHandle;
import top.turboweb.client.core.StreamHandler;
import top.turboweb.http.core.message.ByteRequestMessage;
import top.turboweb.http.core.message.Headers;
import top.turboweb.http.core.message.RequestLine;
import top.turboweb.http.core.message.RequestTarget;
import top.turboweb.http.core.message.StatusLine;
import top.turboweb.http.core.message.HttpRequestMethod;

ByteRequestMessage request = new ByteRequestMessage(
        new RequestLine(HttpRequestMethod.GET, new RequestTarget("https://example.com/big.bin")),
        new byte[0]);

StreamHandle handle = engine.stream(request, new StreamHandler() {

    @Override
    public void onHeaders(StatusLine statusLine, Headers headers) {
        // 响应头到达，此后开始递送分块
    }

    @Override
    public void onData(byte[] chunk) {
        // 分块内容已拷贝，归调用方所有，引擎不复用
    }

    @Override
    public void onComplete() {
        // 全部分块递送完毕
    }

    @Override
    public void onThrowable(Throwable t) {
        // 连接失败、中途断开、超时或主动取消
    }
});
```

回调语义：

- 四个回调按"头、分块、终态"的到达顺序触发，响应头到达时回调一次 `onHeaders`；
- `onComplete` 与 `onThrowable` **恰好到达其一，永不双发、永不悬空**，资源清理应锚在终态回调上；
- 分块数组由引擎拷出，回调返回后仍然可用；
- 回调在引擎的 netty event loop 线程上直接触发，**回调内不得阻塞**，耗时处理应另行提交出去；
- 传输失败不经由异常抛出，经 `onThrowable` 递送；`stream` 方法自身只在参数非法、请求目标不是绝对地址、引擎已关闭时抛出异常。

取消经返回的 `StreamHandle` 发起，可在任意回调内或任意线程调用：

```java
handle.cancel();
```

`cancel()` 重复调用只生效一次，取消动作本身不抛异常。取消后引擎终止响应接收，未递送的分块不再到达；若终态尚未到达，流会以 `onThrowable(new CancellationException("流式请求已取消"))` 收场。

聚合入口 `request(...)` 本身就是流式入口的聚合封装：内部挂一个累积型 `StreamHandler`，阻塞等待终态后构造 `ByteResponseMessage`。因此流式的全部规则（拦截器、绝对地址校验、回调线程）同样适用于聚合请求。

## 7. 拦截器

请求拦截器在消息上线前执行，聚合与流式两个入口都生效：

```java
public class TraceInterceptor implements HttpClientInterceptor {

    @Override
    public void interceptRequest(ByteRequestMessage request) {
        request.headers().set("X-Trace-Id", UUID.randomUUID().toString());
    }
}

ReactiveHttpClientEngine engine = ReactiveHttpClientEngine.builder()
        .interceptor(new TraceInterceptor())
        .build();
```

- 多个拦截器按**注册顺序**依次调用，后注册的看到先注册改写后的消息；
- 请求头可读写；请求行与请求体在消息构造期固定，不应改动；
- 响应侧不设拦截点，响应头、分块与终态归调用方提供的 `StreamHandler` 处置；
- 拦截器只在引擎层生效，rest 门面与声明式客户端最终都经引擎发送，因此同样被拦截。

## 8. 线程模型与资源管理

| 场景 | 行为 |
| --- | --- |
| `engine.request(...)` / `RestHttpClient` 各方法 / 声明式代理方法 | 阻塞调用线程，直到响应终态到达 |
| `StreamHandler` 的四个回调 | 在 netty event loop 线程触发，不得阻塞 |
| 返回的 `ChannelFuture` 类异步结果 | 客户端不提供；发送结果经聚合返回值或流式回调反映 |

资源生命周期：

- 引擎持有连接池与事件循环组，重对象应全局共享；
- `close()` 幂等，重复调用无副作用；
- 关闭只释放**引擎自建**的资源：透传的 `ConnectionProvider` 不归引擎释放，由注入方自行管理；事件循环组恒由引擎释放；
- 关闭时已发起的请求不强行中断，待其自然收尾；释放动作对每项资源的等待上限为 10 秒；
- 关闭后调用请求入口抛 `IllegalStateException("引擎已关闭，不可再发起请求")`；
- `RestHttpClient` 与 `ReactiveClientConfig` 无可变状态，可跨线程共享；传输资源随引擎生命周期。

## 9. 声明式客户端（实验阶段）

> **实验特性，不推荐生产使用。** 本节的接口、注解与语义均可能在后续版本调整，不做兼容性承诺；当前也没有对分片响应、异常报文、连接复用边界等场景的配套验证。生产环境请使用[第 5 节](#5-rest-门面)的 rest 门面。

声明式客户端把"接口方法"映射为"远程调用"：方法上标注请求方式与路径，参数标注取值来源，调用返回值即响应解码结果。代理实现由 ByteBuddy 在运行期生成，接口的全部方法都委托给同一份 `RemoteHttpProxy` 配置承接。

### 9.1 声明端口接口

传入的必须是**接口类型**，每个被调方法须恰带一个请求方式标注（`@Get`、`@Post`、`@Put`、`@Patch`、`@Delete`），返回类型按 9.8 的规则承接。类型不是接口在生成代理时即拒绝，方法标注不合规在调用时拒绝，两者都抛 `IllegalArgumentException`。

```java
import top.turboweb.client.declarative.annotation.CommonHeader;
import top.turboweb.client.declarative.annotation.CommonHeaders;
import top.turboweb.client.declarative.annotation.Namespace;
import top.turboweb.http.core.annotation.binder.BeanJson;
import top.turboweb.http.core.annotation.binder.PathParam;
import top.turboweb.http.core.annotation.binder.QueryParam;
import top.turboweb.http.core.annotation.router.Get;
import top.turboweb.http.core.annotation.router.Post;
import top.turboweb.http.core.annotation.router.Route;

@Route("/users")
@Namespace("user")
@CommonHeaders({
        @CommonHeader(name = "Accept", values = {"application/json"})
})
public interface UserPort {

    @Get("/:id")
    User detail(@PathParam("id") long id);

    @Get("/search")
    List<User> search(@QueryParam("keyword") String keyword,
                      @QueryParam("page") int page);

    @Post("/")
    User create(@BeanJson User user);
}
```

路径以 `:名称` 书写路径参数占位段（如 `/users/:id`），查询参数与请求头分别由 `@QueryParam`、`@HeaderParam` 标注。

### 9.2 装配代理

```java
import top.turboweb.client.declarative.RemoteHttpProxy;
import top.turboweb.client.declarative.RemoteHttpProxyProcessor;
import top.turboweb.client.declarative.encoder.JsonContentEncoder;
import top.turboweb.http.core.uri.HttpAddress;

JacksonJsonSerializer serializer = new JacksonJsonSerializer();

RemoteHttpProxy proxy = RemoteHttpProxy.builder()
        .engine(engine)                                   // 必填
        .jsonSerializer(serializer)                       // 必填
        .defaultAddresses(HttpAddress.addressOf("http://localhost:8080"))
        .namespace("user", HttpAddress.addressOf("http://user-service:8080"))
        .defaultContentEncoder(new JsonContentEncoder(serializer))  // 必填
        .build();

UserPort port = new RemoteHttpProxyProcessor().process(UserPort.class, proxy);
```

| 建造者方法 | 说明 |
| --- | --- |
| `engine(HttpClientEngine)` | 传输引擎，必填 |
| `jsonSerializer(JsonSerializer)` | 响应反序列化与 `@BeanJson` 序列化，必填 |
| `defaultAddresses(HttpAddress...)` | 默认命名空间的地址，构建时校验非空 |
| `namespace(String, HttpAddress...)` | 登记命名空间地址，同名命名空间重复进料会并入同一集合并去重 |
| `defaultContentEncoder(ContentEncoder)` | 默认请求体编码器，必填 |
| `customContentEncoder(String mimeType, ContentEncoder)` | 按 MIME 类型登记自定义编码器，重复登记以后者为准 |

`RemoteHttpProxyProcessor#process` 为每对"接口 + 配置实例"生成一次代理类并缓存，重复调用复用同一类型；传入非接口类型抛 `IllegalArgumentException`。默认地址在构建时必须非空，即使全部端口都标注了命名空间也不例外。

### 9.3 命名空间与地址

- 方法上的 `@Namespace` 优先于声明类上的 `@Namespace`，两级都没有标注时使用默认地址；
- 每次调用在解析出的地址数组中**随机取一个**，把负载摊到命名空间内的各地址上；
- 标注指向未登记的命名空间时抛 `IllegalArgumentException`；
- 登记了命名空间却没有进料任何地址时，调用抛 `IllegalStateException`。

### 9.4 请求方式与路径

- 方法必须恰带一个请求方式标注；缺少或带有多个都拒绝（`IllegalArgumentException`）；
- 声明类上的 `@Route` 提供基础路径，与方法标注的路径经 `PathHelper` 合并为标准路径：补前导斜杠、剥尾斜杠、不允许连续斜杠，各级都提不出路径段时拒绝；
- 路径参数在目标串中以 `:名称` 占位，冒号后紧跟斜杠或串尾的冒号不视为占位段；
- 占位段按 `@PathParam` 的取值渲染，取值做百分号转义（空格为 `%20`），渲染完成后剥除结尾斜杠（根路径保留）；
- 占位段找不到取值时拒绝（`IllegalArgumentException`）；`@PathParam` 实参为 `null` 时不参与装配，同样触发缺值拒绝。

### 9.5 查询参数与请求头参数

- `@QueryParam("名称")` 标注的实参按标注名装配为查询参数，实参为 `null` 时跳过；同名多个参数以后出现者的取值为准，每个参数名只保留一份；
- 查询段在完整地址之后以 `?` 衔接，参数名与取值按 UTF-8 百分号转义，条目按标注名首现顺序排列；
- `@HeaderParam("头名")` 标注的实参转为请求头，实参为 `null` 时跳过；同名标注参数的取值按参数顺序并入同一头。

### 9.6 公共请求头与优先级

`@CommonHeaders` 可标在声明类或方法上，`@CommonHeader(name, values)` 作为其条目载体（不能单独标注）。三层来源的优先级：

```text
声明类 @CommonHeaders  <  方法 @CommonHeaders  <  @HeaderParam 参数
```

- 同名头（大小写不敏感）由高优先级层**整体替代**低优先级层的全部取值；
- 高优先级层声明空取值（如 `@CommonHeader(name = "X-Env")`）表示该头不带取值；
- 同一层内同名条目的取值按声明顺序并入同一头；

### 9.7 请求体与内容编码器

请求体由"内容编码器"从方法实参编码得出，编码字节与 Content-Type 在同一结果对象中定型：

- 请求头声明了 `Content-Type` 时：先按 MIME 类型（不区分大小写）查自定义编码器策略表；未命中且类型为 `application/json` 时回退默认编码器；其余类型无承接编码器时抛 `IllegalStateException`；声明值无法解析时同样抛 `IllegalStateException`；
- 请求头未声明 `Content-Type` 时：使用默认编码器，消息头以编码结果的完整 Content-Type 补齐；
- 请求头已声明时，消息头沿用声明值，编码结果的内容类型不覆盖它。

内置的 `JsonContentEncoder` 只承接标注了 `@BeanJson` 的参数：各参数值先转为映射，按参数出现顺序并入同一映射（同名键以后出现者为准）后整体序列化为 JSON；没有 `@BeanJson` 参数（或取值全为 `null`）时编码为空 JSON 对象。编码使用 UTF-8，Content-Type 为 `application/json; charset=UTF-8`。

需要其他请求体形态时实现 `ContentEncoder` 接口，产出 `EncodedContent(body, contentType)`，再经 `customContentEncoder(mimeType, encoder)` 登记。

### 9.8 返回值承接

代理方法按声明返回类型承接响应消息：

| 声明返回类型 | 承接结果 |
| --- | --- |
| `void` | 返回 `null`，不解析响应体 |
| `String` | 响应体按响应字符集解码为文本 |
| 其他类型 | 响应体按响应字符集解码后交 JSON 序列化器反序列化 |

响应字符集的取用规则与 rest 门面一致（响应头声明优先，未声明按 UTF-8）。响应体为空时返回 `null`。注意声明式路径**不暴露状态码**：非 2xx 响应同样按上述规则解码返回值，调用方无法从返回值判断成败。需要状态码时请使用 rest 门面。

### 9.9 已知限制

- 只有阻塞的聚合调用，没有流式入口；
- 不暴露状态码、响应头与原始消息；
- 方法级超时、重试等治理能力都没有，只能在引擎侧统一配置；
- 代理类在运行期生成，首次调用有生成开销；接口数量多时需评估类加载与内存成本；
- 注解直接复用服务端路由与参数绑定注解，服务端语义调整会连带影响客户端。

## 10. 异常与错误处理

| 异常 | 触发场景 |
| --- | --- |
| `ClientTransportException` | 聚合请求在连接、发送或接收任一环节失败；等待终态时被中断（中断状态先行恢复） |
| `IllegalArgumentException` | 请求目标不是绝对地址；选项类型未登记装配器；选项与装配器关注类型不符；查询参数合并时目标无法按 URI 解析；选项自行声明 Content-Type；表单字段名或文件类型含非法字符；内置装配器类型被重复登记；声明式默认地址为空；声明式接口缺少或重复请求方式标注、命名空间未登记、路径参数缺值 |
| `IllegalStateException` | 引擎已关闭仍发起请求；rest 门面未设置引擎就 `build()`；声明了 Content-Type 但无法解析或无承接编码器；代理类实例化失败 |
| `NullPointerException` | 必填参数为 `null`；声明式建造者缺必填项（引擎、JSON 序列化器、默认内容编码器） |

传输失败细节经 `ClientTransportException#getCause()` 读取原始原因。流式请求的传输失败不走异常，经 `StreamHandler#onThrowable` 递送。

## 11. 使用限制

- **只支持 HTTP/1.1**：不支持 HTTP/2、WebSocket 客户端与 HTTP/3；
- **不做重试与熔断**：治理能力需要在上层自行封装，或经拦截器与自定义引擎组合；
- **不支持请求体流式上传**：请求体一律以字节数组整体承载，`request(...)` 与 `stream(...)` 都先拿到完整字节再上线；
- **声明式客户端为实验特性**：不推荐生产使用，详见[第 9 节](#9-声明式客户端实验阶段)。

## 下一步

- [定制：序列化与实体校验](./custom-serializer-validation.md)：替换 JSON 序列化器
- [框架参数调整](./config.md)：服务端与 HTTP 层的全局参数
- [WebSocket](./websocket.md)：服务端长连接

[首页](../README.md) | [快速入门](./quickstart.md) | [响应体系](./response.md)