# 29 · 双服务 API 错误契约

> 对应 Issue：[#145](https://github.com/qingshuixiaohang/kuros/issues/145)、[#146](https://github.com/qingshuixiaohang/kuros/issues/146)
> 对应 ADR：[0014 · 用户服务和内容服务遵循同一应用层错误契约](../adr/0014-application-api-error-contract.md)

## 一、架构迁移全景：为什么要给错误定一套"标准信封"

项目把后端拆成了两个服务——内容域 `kuros-backend`（帖子、评论、互动这些内容的事）和用户域 `kuros-user`（登录、用户资料、关注这些人的事）。拆完之后，浏览器是经过网关分别调用这两个服务的。这时候冒出一个以前单体时不明显的问题：**两个服务出错时，返回的东西不统一**。

**错误信封**就是解决这件事的手段：后端返回错误时，不管什么错，都用一套固定格式把它"包起来"，客户端只需要认固定的字段，不用猜这次错误是什么结构。

在此之前，两个服务只覆盖了一部分业务异常。剩下的几类错误会掉进 Spring 的默认响应：请求体是坏 JSON、参数类型对不上、上传文件超限、以及没预料到的异常。这些情况下客户端拿不到稳定的 **错误码（code）**——也就是一个固定的英文标识，客户端拿它做分支判断，不能依赖人看的文案。更糟的是，`ResourceNotFoundException`（资源不存在异常）还会把默认错误码误标成 `POST_NOT_FOUND`：明明查的是评论或用户，错误码却说"帖子不存在"。

这次改造让两个服务各自输出同一条错误信封：

```json
{
  "code": "INVALID_REQUEST",
  "message": "请求体格式不正确"
}
```

**术语**：`code` 是给程序看的错误码，客户端分支只依赖它；`message` 是面向用户展示的文案。

`fieldErrors`（字段级错误明细）只在 **Bean Validation**（Spring 的字段校验注解机制，比如 `@NotBlank`、`@Size`，请求进来先按注解检查一遍）或参数绑定产生字段映射时才出现。业务异常继续保留细分错误码；资源不存在时，由抛出点显式提供 `POST_NOT_FOUND`、`COMMENT_NOT_FOUND`、`MEDIA_NOT_FOUND`、`REPORT_NOT_FOUND` 或 `USER_NOT_FOUND`——哪个资源没了，就明确说哪个。

这次**没有新增跨服务的 common 模块**。两个服务按同一份契约各自维护自己的异常处理器，避免为了少量共享代码引入版本同步和发布耦合——改一个服务的代码，不想被另一个服务的发布节奏拴住。

## 二、关键难点解析

### 1. 稳定错误码与展示文案分离

客户端的分支逻辑只认 `code`，`message` 只负责给人看。遇到没预料到的异常，固定返回 `INTERNAL_ERROR`：服务端照样记录完整堆栈和 requestId（一次请求的唯一编号，用来把日志串起来），但响应里不返回异常消息、类名或堆栈——这些内部细节不能暴露给客户端。

### 2. 校验错误不能压成单字段

请求字段校验失败（`MethodArgumentNotValidException`）和参数绑定失败（`BindException`）这两类错误，都要从 `BindingResult`（Spring 保存校验/绑定结果的对象）里把"哪个字段错了"提取出来，并且用 `LinkedHashMap + putIfAbsent` 保持稳定顺序——同一个请求多次处理，字段错误的排列顺序不变。普通错误直接省略 `fieldErrors` 这个字段，不再混用 `null` 和空对象两种表示。

### 3. 资源码由生产者选择

`ResourceNotFoundException` **不再提供默认错误码的构造器**。这样编译器会迫使每个调用点自己表达"是哪个资源没了"，避免以后新增一种资源（比如新增了"合集"），却没人改代码，静默沿用了 `POST_NOT_FOUND`。`kuros-user` 当前 404 的生产者只有用户查询这一种，所以保留 `USER_NOT_FOUND` 映射。

### 4. 容器上限与应用校验是两层

业务层仍然负责 10 MB 图片的规则（这是应用自己的校验）。但请求进入 Spring MVC 之前，**Servlet 容器**（Tomcat 这一层，管接收和解析 HTTP 请求）可能更早一步就把超大请求拒了，抛出 `MaxUploadSizeExceededException`。两个服务把这类异常统一映射成 `413 UPLOAD_TOO_LARGE`（413 表示请求体太大）。本地最小 Compose 栈随后用一个 15 MB 的 multipart（浏览器上传文件用的表单格式）请求验证了真实的容器链路，响应确实是 HTTP 413 和 `UPLOAD_TOO_LARGE`。

### 5. 框架级 4xx 不能被通用 500 吞掉

有几类框架错误本来属于 **4xx（客户端错误，请求本身有问题）**，但如果不单独映射，会掉进兜底的通用 500（**服务端错误**），语义就错了：

- multipart 请求缺了必填的 part，抛 `MissingServletRequestPartException`——它不是 `ServletRequestBindingException` 的子类，普通的参数绑定兜底接不住它；
- `Accept` 头和接口能返回的内容类型不兼容，抛 `HttpMediaTypeNotAcceptableException`。

两者现已分别映射为 400 `INVALID_REQUEST` 和 406 `NOT_ACCEPTABLE`，并补齐了 405（请求方法不允许）、415（请求的媒体类型不支持）的契约测试。406 的响应要显式声明 JSON，因为客户端拒绝 JSON 时，普通的**内容协商**（服务端按客户端 `Accept` 头挑返回格式的过程）会把错误信封也一起丢掉，客户端就什么都解析不出来了。

### 6. 测试接缝

契约测试（专门验证"响应格式是否符合约定"的测试）直接经过应用的异常处理器，分别验证坏 JSON、缺查询参数、缺 multipart part、字段校验、405、406、415 和未知异常。应用级回归还覆盖真实的 SaToken（会话鉴权）、CSRF（防跨站请求伪造）和业务端点，避免接口契约只在孤立的单元测试里成立、一接上真实链路就崩。

## 三、简历 STAR 写法

- **S（情境）**：两个 Spring 服务对异常的处理不一致，部分框架错误返回 Spring 默认响应，客户端拿不到统一 `code`；资源不存在还可能被误标成帖子错误码。
- **T（任务）**：在不引入共享模块的前提下，让所有应用层 4xx/5xx 都返回稳定、可解析、且不泄露内部信息的错误信封。
- **A（行动）**：统一两个服务的 `@RestControllerAdvice`（Spring 里统一拦截异常、统一写响应的入口），覆盖绑定、校验、上传、方法、媒体类型、静态资源和未知异常；把资源错误码改成调用点必填；补齐文档和 Compose 的 413 断言。
- **R（结果）**：backend 契约测试 9/9、应用级 41/41，user 契约 8/8、登录集成 7/7；两侧测试源码编译通过，资源错误码不再依赖默认猜测，最小 Compose 栈也实测返回 413 `UPLOAD_TOO_LARGE`。

## 四、原理详解

一个请求从进来到返回错误，处理顺序是这样的：

```text
request enters Servlet container
  ├─ container rejects oversized body
  │    -> MaxUploadSizeExceededException
  │    -> 413 UPLOAD_TOO_LARGE
  └─ Spring MVC dispatch
       ├─ JSON unreadable / type mismatch / missing parameter
       │    -> 400 INVALID_REQUEST
       ├─ Bean Validation
       │    -> 400 VALIDATION_FAILED + fieldErrors
       ├─ domain exception
       │    -> domain status + explicit stable code
       └─ unhandled exception
            -> log with requestId -> 500 INTERNAL_ERROR
```

核心原则：**错误处理器越具体越优先**，`Exception.class` 只负责最后兜底。日志里保留完整的内部上下文（堆栈、requestId），响应里只暴露安全、稳定的信息。前端拿 `code` 做分支，拿 `message` 做展示，两者互不干扰。

## 五、面试八股文整理

**问：为什么每个服务复制错误处理器，而不抽一个 common 模块？**

答：当前两个服务真正共享的只有"信封长什么样"这一件事，异常类型和领域错误码仍然各自拥有。复制少量明确的代码，比建立一个横跨所有服务的发布依赖更简单，也避免某个服务升级时被 common 的版本锁住——为了省几十行代码，换来每次改契约都要双服务联动发布，不划算。

**问：为什么资源不存在不让异常类提供默认错误码？**

答：默认码会把**本该在编译期回答的问题推迟到线上**。要求调用点显式传码后，新增一种资源类型时，编译器立刻就能暴露"这个调用点忘了说是什么资源"，而不是等上线后看线上错误码才发现误报。

**问：为什么未知异常还要记录完整堆栈？**

答：客户端不该看到内部实现细节（SQL、路径、框架类名），但服务端必须保留排障证据。requestId 就是那个"桥梁"：把客户端看到的安全响应，和服务器日志里的完整上下文关联起来，出问题时能顺着编号查到现场。

**问：为什么 `fieldErrors` 缺失，而不是返回空对象？**

答：字段错误的"不存在"和"存在但为空"应该只有一种表示。省略这个字段，普通错误的信封更小，也消除了客户端要同时处理 `null` 和 `{}` 的两套分支逻辑。

## 六、技术选型对比

| 方案 | 判断 |
| --- | --- |
| 继续依赖 Spring 默认错误响应 | 拒绝；客户端无法稳定按 `code` 分支 |
| 两个服务各自维护一致 handler | 采用；契约一致，领域异常仍由服务拥有 |
| 新建 common 模块共享 handler | 暂不采用；当前共享收益不足，增加发布耦合并不能消除领域差异 |
| 资源异常保留默认 `POST_NOT_FOUND` | 拒绝；错误码依赖调用点记忆，容易线上误报 |
| 未知异常直接返回异常消息 | 拒绝；可能泄露 SQL、路径和框架内部信息 |

## 七、面试叙事模板

**30 秒版**：我统一了后端和用户服务的 API 错误契约。坏 JSON、缺参数、405/406/415、上传超限和未知异常，现在都返回稳定的错误信封，资源不存在必须由调用点显式给出资源码。补上契约测试和真实端点回归后，backend 41 个应用级用例和 user 登录链路全部通过，最小 Compose 栈也实测返回 413 `UPLOAD_TOO_LARGE`。

**2 分钟版**：这个项目拆成 backend 和 user 之后，两边只处理了部分业务异常，框架错误会掉进 Spring 默认响应，客户端拿不到统一 `code`；更危险的是资源不存在曾经有默认的 `POST_NOT_FOUND`，新增资源类型很容易误报。我的做法是先用契约测试把框架边界写成 RED（先写一个预期失败的测试），再在各服务补处理器：坏 JSON、查询参数、multipart part 统一成 `INVALID_REQUEST`，字段校验保留 `fieldErrors`，405/406/415 分别保留正确的 HTTP 语义，上传超限是 `413 UPLOAD_TOO_LARGE`，未知异常只返回 `INTERNAL_ERROR`，并在服务端带 requestId 记完整堆栈。资源异常类移除默认码，所有调用点必须显式选择资源类型。最后跑 backend 应用级 41/41、user 登录集成 7/7，并在最小 Compose 栈实发 15 MB 的 multipart 请求，确认容器链路真的返回 413 `UPLOAD_TOO_LARGE`。两个服务没有抽 common 模块，因为共享面只有信封形状，领域异常各自拥有，复制少量明确代码比引入跨服务发布耦合更划算。
