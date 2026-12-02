# 资源注入

框架在装配期把需要统一关闭的资源收进资源管理器（`ResourceManager`），再把只读查询视图（`ResourceProvider`）注入给需要资源的组件。本文说明资源的空间划分、查询方法、内置资源清单，以及中间件等组件如何取用资源、由谁释放。

## 1. 装配过程

资源在 `HttpServerRuntime.Builder#build()` 中建立并注入，顺序如下：

1. 创建资源管理器建造者；
2. 把中间件链销毁适配器登记为托管资源；
3. 按登记顺序把应用经建造者传入的自定义资源登记进自定义空间；
4. 创建请求微任务执行器与任务卸载执行器，作为内置资源在构建时一次性传入，传入顺序即释放顺序；
5. 构建资源管理器；
6. 沿中间件链逐个调用 `init(resourceProvider)`，随后锁定链；
7. 装配响应消息写出器，对内置与自定义写出处理器各调用一次 `init(resourceProvider)`；
8. 装配请求编排器，编排器与写出器按资源名从管理器取用执行器。

资源管理器由 `HttpServerRuntime` 持有，应用关闭时（`HttpServerRuntime#close()`）统一释放。

## 2. 三个空间

| 空间 | 登记方式 | 能否查询 | 查询入口 |
| --- | --- | --- | --- |
| 内置空间 | 构建时按资源名表一次性传入 | 能，只能按名查 | `getBuiltinResource` 系 |
| 自定义空间 | 链式登记，可指定名字 | 能，按名或按类型查 | `getResource` 系 |
| 托管空间 | 链式登记，不带名字 | 不能 | 无，只参与统一释放 |

- 内置与自定义空间的名字互不影响：同名资源可以同时存在于两个空间，按对应入口查询，不会串。
- 内置资源只能经 `getBuiltinResource` 取用，自定义资源只能经 `getResource` 取用；两个空间不互相回落。
- 托管资源没有名字，任何查找接口都取不到，只在释放时被关闭。框架用它登记中间件链的销毁适配器。
- 应用经 `HttpServerRuntime.Builder#resource(String, AutoCloseable)` 登记自定义资源，构建期进入自定义空间；不登记时自定义空间为空。登记方式见第 5 节。

## 3. 查询方法

`ResourceProvider` 只有查询方法，没有释放方法：

| 方法 | 空间 | 语义 | 失败情形 |
| --- | --- | --- | --- |
| `getBuiltinResource(String)` | 内置 | 按名精确查找 | 名字不存在 |
| `getBuiltinResource(String, Class<T>)` | 内置 | 按名查找并校验类型 | 名字不存在、类型不符 |
| `getResource(String)` | 自定义 | 按名精确查找 | 名字不存在 |
| `getResource(String, Class<T>)` | 自定义 | 按名查找并校验类型 | 名字不存在、类型不符 |
| `getResource(Class<T>)` | 自定义 | 按类型查找，必须恰好命中一个 | 零个命中、多个命中 |

失败统一抛 `ResourceException`（运行期异常），消息指名出错的资源或类型。类型参数传 `null` 抛 `NullPointerException`。

按类型查询只存在于自定义空间，且要求恰好命中一个：自定义空间中零个匹配或多个匹配都按失败处理。内置资源没有按类型查询的入口，必须按名取用，名字写错直接抛异常，不会静默返回 `null`。

## 4. 内置资源

框架登记两项内置资源，资源名常量在 `top.turboweb.http.server.ResourceNames`：

| 常量 | 资源名 | 类型 | 承载的任务 | 替换方式 |
| --- | --- | --- | --- | --- |
| `MICRO_TASK_EXECUTOR` | `microTaskExecutor` | `VirtualThreadMicroTaskExecutor`（`MicroTaskExecutor` 接口） | 请求编排任务：中间件链、控制器、内容解析与参数绑定 | 不可整体替换，行为经 `HttpConfig` 的调度限流参数调整 |
| `TASK_OFFLOAD_THREAD_POOL` | `taskOffloadThreadPool` | `MicroTaskExecutor` | 流式响应写出凭据的完成任务，使续流脱离写出落定线程 | `HttpServerRuntime.builder().taskOffloadExecutor(...)` 整体替换；未传入时为 `PlatformThreadMicroTaskExecutor.of("task-offload-micro-task")` |

按接口类型取用即可，不必依赖具体实现类：

```java
MicroTaskExecutor offload = resourceProvider.getBuiltinResource(
        ResourceNames.TASK_OFFLOAD_THREAD_POOL, MicroTaskExecutor.class);
```

两个执行器的装配口径、调度限流参数与替换约束见[背压与事件卸载](./backpressure-offload.md)。

## 5. 登记自定义资源

应用侧经 `HttpServerRuntime.Builder#resource(String, AutoCloseable)` 登记自定义资源：

```java
HttpServerRuntime runtime = HttpServerRuntime.builder()
        .routeRegister(routeRegister)
        .resource("dataSource", dataSource)
        .build();
```

资源在构建期进入自定义空间，持有 `ResourceProvider` 的组件（如中间件）按名或按类型查询：

```java
public class DataSourceMiddleware extends Middleware {

    private AutoCloseable dataSource;

    @Override
    public void init(ResourceProvider resourceProvider) {
        dataSource = resourceProvider.getResource("dataSource");
    }

    @Override
    public Object invoke(HttpContext ctx) {
        return next(ctx);
    }
}
```

登记的校验在 `build()` 时执行，规则与资源管理器建造者的 `addResource` 一致：名字不能为空、资源不能为 `null`，名字重复或同一实例重复登记（包括与内置资源是同一实例）都拒绝。资源由框架随应用关闭统一释放，业务侧不要自行关闭。

## 6. 注入点

### 6.1 中间件

`Middleware#init(ResourceProvider)` 在链装配完成、资源管理器就绪之后调用，每个中间件调用一次，顺序为链头到链尾。分支中间件覆写了这个方法，把同一个提供者原样交给分支内的每个成员。

中间件可以把提供者留在字段里供请求期使用——资源管理器构建后是只读视图，可被多线程并发读取；也可以只在 `init` 里取用一次。

```java
public class OffloadMiddleware extends Middleware {

    private MicroTaskExecutor offload;

    @Override
    public void init(ResourceProvider resourceProvider) {
        offload = resourceProvider.getBuiltinResource(
                ResourceNames.TASK_OFFLOAD_THREAD_POOL, MicroTaskExecutor.class);
    }

    @Override
    public Object invoke(HttpContext ctx) {
        return next(ctx);
    }
}
```

取到的内置资源由框架在应用关闭时释放，中间件不要自行关闭。中间件自己创建的资源仍按[中间件的使用](./middleware.md)的约定在 `init` 中创建、在 `destroy` 中释放。

### 6.2 响应写出处理器

`MessageWriteHandler#init(ResourceProvider)` 是接口默认方法，默认空实现。响应消息写出器在构造时对内置处理器与自定义处理器各调用一次，内置的流式写出处理器经此取用任务卸载执行器。应用级自定义写出处理器的注册入口当前版本未开放，这一注入点目前由内置处理器使用，契约见[定制：响应写出策略](./custom-response-writing.md)。

## 7. 生命周期与边界

- 提供者是只读视图，不含释放操作。需要资源的组件只能查询，无法在服务期内提前关闭资源。
- 释放只由资源管理器执行：`HttpServerRuntime#close()` 调用统一的 `free()`，按登记顺序逐个关闭，单个资源关闭失败只记录日志，不中断其余资源；重复关闭是幂等操作。
- 释放顺序：链式登记的资源按登记先后释放，内置资源按传入顺序在后。框架先登记中间件链销毁适配器、再登记应用的自定义资源，因此中间件的 `destroy` 先于自定义资源关闭，二者又都先于两个执行器关闭；内置资源中请求微任务执行器先于任务卸载执行器关闭。
- 释放后的资源仍留在查询表中，但没有使用价值，业务侧不要保存跨应用生命周期的引用。
- 运行期不要经 `HttpServerRuntime#getResourceManager()` 取到管理器后自行调用释放方法：提前释放会关闭执行器，后续请求无法受理。

[首页](../README.md) | [中间件的使用](./middleware.md) | [背压与事件卸载](./backpressure-offload.md)