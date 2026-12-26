# ADR-0005 契约发布前收紧五条规则

> **状态**: 已批准，项目负责人 2026-12-27
> **日期**: 2026-12-27
> **改动范围**: 蓝图 6.2 和 6.5、契约。REST 约定和身份模型是单向门，所以按蓝图 17.3 走 ADR

## 原因

契约还没有发布，没有存量客户端，现在改不算破坏。发布以后再改，对接的系统都要跟着改。M3 的里程碑评审（2026-12-26）找出五条规则，默认太松，或者会让调用方误会。

## 决定

| 点 | 以前 | 现在 | 公开的做法 |
| --- | --- | --- | --- |
| 90 | 换会话令牌时不写 `identity_level`，就是最高的 `verified` | 就是 `unverified`。宿主核实过这个用户，才写 `verified` | OWASP：[没有明确给的，默认不给](https://devguide.owasp.org/en/02-foundations/03-security-principles/) |
| 125 | 同一个 `external_user_id`，核实过的和没核实过的是同一个终端用户，看到的会话也一样 | 是两个终端用户，互相看不到对方的会话。服务端密钥直接带的 `external_user_id` 算核实过的 | [Intercom](https://www.intercom.com/help/en/articles/10589769-authenticating-users-in-the-messenger-with-json-web-tokens-jwts)：没有核实的，按没登录的访客算 |
| 124 | JSON 正文里有契约没写的字段，悄悄忽略 | 400 `invalid_request`，`detail` 写出是哪个字段 | Stripe 的错误码 [`parameter_unknown`](https://docs.stripe.com/error-codes)；[ProtoJSON](https://protobuf.dev/programming-guides/json/) 的解析器默认拒绝不认识的字段 |
| 111 | 402 `budget_exceeded` 和 403 `forbidden` 存在幂等键上，24 小时里同一个键都得到它，加了预算也一样 | 不存，和 429、503 一样：这个请求什么都没做，同一个键再发会真的执行 | [Stripe](https://docs.stripe.com/api/idempotent_requests)：没有开始执行的请求，结果不存 |
| 126 | 匿名令牌过期 7 天内能续，一直续就一直有效 | 从第一张令牌算起，30 天以内照旧能续，之后是新访客 | OWASP：[会话要有一个绝对的期限](https://cheatsheetseries.owasp.org/cheatsheets/Session_Management_Cheat_Sheet.html#absolute-timeout)，不管用得多勤 |

另外契约里写明：回答里可能有 `[phone]` 这样的占位符，是引擎换掉的个人信息。只加说明，不改行为。

## 考虑过的其他做法

| 做法 | 为什么不选 |
| --- | --- |
| 90：把 `identity_level` 改成必填 | 一样安全，但最简单的接入也要先弄懂等级才能跑通 |
| 125：没核实过的令牌照旧，只挡住它读旧会话 | 两边写进同一个终端用户，核实过的人会看到别人冒他的名说的话 |
| 124：照旧忽略，在响应头里提醒 | 写错字段名的人多半不看响应头 |
| 111：所有 4xx 都不存 | 400、404、422 再发一次还是同样的结果，存不存都一样；只有这两种会随设置改变 |
| 126：在库里记下每张令牌，发现旧的再用就全部作废 | 每次续都要写库；匿名访客的权限最低，用不上 |

## 影响

- 蓝图 6.2 和 6.10 各改几格、6.5 加一段、7.1 补一句，版本升到 v1.5，打标签 `blueprint-v1.5`。
- 宿主忘了写 `verified` 时，登录过的用户看不到自己以前的会话，接入时马上看得出来。
- 访客核实身份以后换了令牌，就是另一个终端用户，之前没核实时的会话不跟过去。
- 以后新加的可选字段，要等引擎全部升级完才能用：滚动发布的几分钟里，旧实例会回 400。

## 迁移

契约还没有发布，没有存量客户端。数据库里已有的终端用户都算核实过的。
