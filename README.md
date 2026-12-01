<br/><br/>


<p align="center">
 <img src="./docs/image/logo.png" alt=""/>
</p>

<div align="center">

![Gitee Stars](https://gitee.com/turboweb/turboweb/badge/star.svg?theme=dark)
![Forks](https://gitee.com/turboweb/turboweb/badge/fork.svg?theme=dark)
![License](https://img.shields.io/badge/License-Apache--2.0-red)

</div>

<br/><br/><br/>


## TurboWeb 简介

**TurboWeb** 是一个基于 Netty 与 JDK 21 虚拟线程（Loom）的 Java Web 框架，面向高并发场景设计。请求处理全程采用同步编程模型，由虚拟线程承载阻塞操作，在保持代码直观的同时具备异步框架级别的吞吐能力。

使用 TurboWeb 不需要引入回调、响应式或链式 API，也不需要掌握 Mono、Flux 之类的反应式类型。路由经 `@Route`、`@Get` 等注解声明，控制器形参用取参注解直接声明为业务类型，其余工作由框架在构建期与请求期完成。

## 核心特性

**_可定制的处理链路_**

请求处理的每个环节都提供扩展接口：中间件链、参数解析器、内容解析器、JSON 序列化器、异常处理器、会话管理器均可注册或替换，任务卸载执行器也可整体接管。默认实现覆盖常规场景，调整行为无需修改框架源码。

**_同步编程模型，异步级吞吐_**

请求处理全部在虚拟线程上执行，不使用固定大小的传统线程池。每个请求持有独立线程，可承载的并发量不受线程池容量限制，业务代码保持同步写法。

**_长连接支持_**

SSE 为内置能力，无需第三方依赖即可构建推送类应用，连接生命周期由 Netty 驱动。WebSocket 由独立的 `WebSocketServerRuntime` 接入，与 HTTP 应用共用同一条连接管道。

**_注解路由与注解取参_**

`@Route` 声明类级路径前缀，`@Get`、`@Post` 等声明请求方式与方法路径；形参使用 `@PathParam`、`@QueryParam`、`@BeanJson` 等注解直接声明业务类型，无需从上下文逐项取数。框架经**方法句柄**调用控制器，路径与参数在构建期完成校验。

**_响应写出的背压控制_**

响应写出具备背压控制：写出通道不具备可写条件时，上游暂停产出，通道恢复可写后自动续推。慢客户端与大响应体场景下内存占用有上界，流式推送与大量长连接无需依赖无界缓冲。

**_消息化的响应写出管线_**

返回值统一装配为响应消息，再按消息类型分派到专用写出处理器：字节、JSON、chunked 流式与 SSE 各有内置实现。同一连接上的响应按序写出，写出失败自动关闭通道，避免高并发下响应交错。文件响应经 `HttpResult.fileOf` 声明，文件名按 RFC 5987 编码，中文文件名可在主流浏览器正确下载。

**_轻量启动_**

不使用 XML 配置，也不扫描 classpath，装配代码只需数行。框架启动耗时在百毫秒量级，常驻内存在几十 MB 量级，适用于开发调试、小型部署与集群服务。

**_部署形态自由_**

TurboWeb 不依赖 Servlet 容器，也不依赖任何依赖注入框架，组件全部经建造者显式装配。服务器实现 `AutoCloseable`，可由宿主容器托管启动与销毁；既可以作为独立进程运行，也可以作为普通库嵌入现有 JVM 应用，由宿主负责组件创建与生命周期，框架只承担 HTTP 层。运行时实例彼此独立，同一进程内可并行起停多套互不干扰的服务。

TurboWeb 的定位是：以同步方式编写业务代码，按异步框架的吞吐量承载请求。入门写法见[快速入门](./docs/quickstart.md)。



## 本版本变更说明

2.7.0 对路由登记、HEAD 与 CORS 的响应口径、资源管理以及 HTTP 客户端做了调整，部分旧写法不能直接编译通过。以下按范围列出本版本的主要变化。

- 路由登记改为 `RouteInstance` 值对象：`registerRoute` 收敛为可变参数入口，一条记录承载路由类、处理器实例与可选实例前缀；最终路径按登记表前缀、实例前缀、类级 `@Route` 与方法路径四级合并。
- HEAD 请求按同路径的 GET 处理器响应，只写状态行与响应头，响应体不写。
- CORS 按 Fetch 规范写出：允许来源回显请求的实际值并声明 `Vary`；开启凭证时来源与可暴露响应头的通配组合在构建期拒收，方法、请求头与可暴露响应头的取值在配置期按 RFC 9110 token 校验；OPTIONS 短路只覆盖带 `Access-Control-Request-Method` 的预检，其余 OPTIONS 正常经过中间件链与路由。
- 资源管理器开放应用级自定义资源登记：`resource(name, resource)` 登记的资源进入自定义空间，中间件等组件经资源提供者按名或按类型取用，应用关闭时统一释放；释放顺序为中间件 `destroy`、自定义资源、内置执行器。
- HTTP 客户端引入请求装配器体系与声明式调用模型：按选项的运行时类型选择装配器，JSON 请求带 charset，自定义装配器经建造者登记；客户端改为经建造者构造，引擎必填；声明式代理仍处实验阶段，不推荐生产使用。
- WebSocket 入站消息按会话串行调度：同一会话按到达顺序逐帧回调，不同会话并发推进；待执行队列积压上限为 32 条，可改用工作窃取执行器。
- 连接上限以信号量许可计量：超限被拒的连接不占名额，其关闭不释放名额。
- 500 错误页的堆栈回显改由配置控制，默认不回显。

## 目录

[快速入门——第一个“Hello World”](./docs/quickstart.md)

[路由体系](./docs/router.md)

[请求体系](./docs/request.md)

[响应体系](./docs/response.md)

[背压与事件卸载](./docs/backpressure-offload.md)

[资源注入](./docs/resource.md)

[异常处理器](./docs/exceptionhandler.md)

[中间件的使用](./docs/middleware.md)

[多分支执行管线](./docs/mbel.md)

[Cookie](./docs/cookie.md)

[Session](./docs/session.md)

[WebSocket](./docs/websocket.md)

[框架参数调整](./docs/config.md)

[HTTP客户端](./docs/httpclient.md)

[定制：参数解析器](./docs/custom-parameter-parser.md)

[定制：响应写出策略](./docs/custom-response-writing.md)

[定制：序列化与实体校验](./docs/custom-serializer-validation.md)
