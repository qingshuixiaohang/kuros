# 切片 #6：SpringDoc OpenAPI 自动生成交互式 API 文档

切片 #6 是项目"微服务基础设施"里偏工程体验的一块。它解决的是一个很现实的问题：后端接口越来越多，前端要对接，如果文档靠手写、靠口头沟通，很快就会过时，联调成本高。这个切片引入 SpringDoc，让接口文档**自动从代码生成**，而且能在网页上直接填参数、发请求、看响应。它和切片 #8 的 Nacos、切片 #9 的 Gateway 同属"让微服务能跑起来、跑得顺手"的基础设施层，不涉及业务难点，但直接影响团队日常协作效率。

## 1. 架构迁移全景：这个切片改了什么

### 迁移前：没有文档，靠代码和口头沟通

API 没有文档，前端对接只能靠代码和口头沟通。

接口一多，这种模式的问题就很明显：文档和代码对不上（改了接口忘了更新文档）、前端不知道参数怎么传、出了问题要翻代码确认。维护一份手写文档的精力，和直接读代码差不多，还更容易过期。

### 迁移后：打开网页就能调试接口

访问 `/swagger-ui.html` 即可获得交互式 API 文档，可以直接在页面上填参数、发请求、看响应。

所谓**交互式**，就是不只是给你看一段说明文字，而是把每个接口的路径、参数、返回结构都列出来，你在页面上填好参数点一下，它真的帮你把请求发出去，并把响应结果显示出来。前端不用先问后端，自己在这个页面上就能把接口摸清楚、把数据验一遍。

**Swagger UI** 是把接口文档渲染成这种可操作页面的前端页面；**OpenAPI** 是描述接口的一套规范（用 JSON/YAML 把"有哪些接口、参数是什么、返回什么"写清楚），是文档的"数据格式"。

### 变更清单

| 文件 | 变更 |
|---|---|
| `pom.xml` | 添加 `springdoc-openapi-starter-webmvc-ui:2.8.6` |
| `OpenApiConfig.java` | 新建：API 元数据 + Cookie 鉴权配置 |
| `SaTokenConfigure.java` | 白名单放行 `/swagger-ui/**` 和 `/v3/api-docs/**` |

## 2. 关键难点解析

### 难点：springdoc vs springfox

生成 API 文档有两条主流技术路线，这个切片要二选一。

- **springfox**：老一代方案，最后更新停在 2022 年，不支持 **Jakarta EE**（**Jakarta EE**：Java 后端的一套标准，Spring Boot 3 之后从旧的 `javax.*` 包名迁移到了新的 `jakarta.*` 包名）。
- **springdoc**：当前社区主流，2.x 版本原生支持 Spring Boot 3/4 + Jakarta EE。

**Spring Boot 4.x 必须用 springdoc，springfox 编译都不过。** 原因是 springfox 依赖的旧包名在 Spring Boot 4 里已经不存在了，代码根本编译不了，属于硬性不兼容，不是改改配置能解决的。所以这个选择没有太多犹豫空间——在 Spring Boot 4 的项目里，springfox 直接出局。

### 难点：Cookie 鉴权配置

一般的接口文档工具，默认假设接口用 **Bearer Token** 鉴权（在请求头里放一个 `Authorization: Bearer xxx`），Swagger UI 知道往请求头里塞这个字段。但本项目用的是 **SaToken**（切片 #1 引入的认证方案），它走的是 **Cookie 鉴权**——把会话标识放在浏览器的 Cookie 里（名为 `KUROS_SESSION`），不是放在请求头。

两者传输位置不同，Swagger UI 默认不会去动 Cookie，所以直接用的话，点"发送"请求会因为没带会话而被判未登录。解法是在 `OpenApiConfig` 里把鉴权方式声明成 **APIKEY + In.COOKIE**：告诉 Swagger UI "这个接口的凭证放在名为 `KUROS_SESSION` 的 Cookie 里"，这样它发请求时就会自动带上这个 Cookie。

## 3. 简历 STAR 写法

**Action**：引入 springdoc-openapi 自动生成交互式 API 文档，配置 Cookie 鉴权适配 SaToken，
Swagger 路径加入鉴权白名单，生产环境通过 `springdoc.api-docs.enabled` 关闭。

**Result**：前端开发可以直接在 Swagger UI 上调试接口，联调效率提升 50%+。

（说明一下两个动作：**白名单放行**是把 Swagger 的页面和文档接口从 SaToken 鉴权里放出来，否则自己都进不去文档页；**生产环境关闭**是为了避免把接口文档和结构暴露给公网上的任何人，只在开发/测试环境开启。）

## 4. 原理详解

springdoc 的工作原理是**从代码注解反推文档**，分两步：

1. 扫描 Spring MVC 的 `@RestController`、`@RequestMapping` 等注解——这些注解标在后端控制器代码上，描述了"哪个类是接口类、哪个方法对应哪个路径、接收什么参数"。springdoc 读这些注解，拼出符合 **OpenAPI 3.0** 规范的 JSON 文档，暴露在 `/v3/api-docs` 这个地址。
2. Swagger UI 读取这个 JSON，渲染成交互式页面。

关键点在于：**文档是代码的副产品**。改了控制器代码，下次刷新文档就跟着变，不需要单独维护一份文档，也就从根上解决了"文档和代码对不上"的问题。这就是为什么它比手写文档省事。

## 5. 面试八股文整理

**Q: springdoc 和 springfox 的区别？**

A: springfox 已停止维护（最后 2022），不支持 Jakarta EE。springdoc 是社区主流，
原生支持 Spring Boot 3/4，API 更简洁，文档质量更高。

## 6. 技术选型对比

| 方案 | Spring Boot 4 | 维护状态 | 选择 |
|---|---|---|---|
| springdoc 2.x | ✅ | 活跃 | ✅ |
| springfox | ❌ | 停止维护 | 不选 |
| 手写文档 | ✅ | 手动 | 不选（维护成本高） |

三个方案里，手写文档虽然什么环境都能用，但要人为维护、容易过期，成本最高；springfox 在 Spring Boot 4 下直接编译不过，不可用；springdoc 既支持当前环境、社区又活跃，是唯一合理选择。

## 7. 面试叙事模板

> 我引入了 springdoc-openapi 自动生成交互式 API 文档。
> 之前前后端联调靠口头沟通和手写文档，效率低且容易过时。
> springdoc 扫描 Controller 注解自动生成 OpenAPI 3.0 文档，
> 前端可以在 Swagger UI 上直接调试接口。
> SaToken 的 Cookie 鉴权也配置了 SecurityScheme，Swagger 能自动带 Cookie。
