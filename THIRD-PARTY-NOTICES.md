# 第三方许可 / Third-Party Notices

本项目本体（`Image-browser.html`、`android-app/` 下的自有代码）以 **MIT** 许可发布，见 [LICENSE](./LICENSE)。

以下开源库随包提供（大部分内联在 `Image-browser.html` 里，`markdown-it` 与 `pdf.js` 放在同级目录），各自保留原有许可：

| 库 | 版本 / 来源 | 许可 | 用途 |
|---|---|---|---|
| **mp4box.js** | 19-03-2022，<https://github.com/gpac/mp4box.js> | BSD-3-Clause | 视频播放器解析 MP4 封装 |
| **marked** | v12.0.2，<https://github.com/markedjs/marked> | MIT | Markdown 渲染（网页端 / 回退路径） |
| **markdown-it** | v15.0.3，<https://github.com/markdown-it/markdown-it> | MIT | Markdown 渲染（外置在 `android-app/app/src/main/assets/md/`，可选） |
| **markdown-it-footnote** | v4.0.0，<https://github.com/markdown-it/markdown-it-footnote> | MIT | 脚注语法 |
| **markdown-it-deflist** | v4.0.0，<https://github.com/markdown-it/markdown-it-deflist> | MIT | 定义列表语法 |
| **markdown-it-task-lists** | v2.1.0，<https://github.com/revin/markdown-it-task-lists> | ISC | 任务清单语法 |
| **markdown-it-sub** | v2.0.0，<https://github.com/markdown-it/markdown-it-sub> | MIT | 下标 `~x~` |
| **markdown-it-sup** | v2.0.0，<https://github.com/markdown-it/markdown-it-sup> | MIT | 上标 `^x^` |
| **markdown-it-attrs** | v4.3.2，<https://github.com/arve0/markdown-it-attrs> | MIT | 行内属性 `{#id .class}` |
| **markdown-it-container** | v4.0.0，<https://github.com/markdown-it/markdown-it-container> | MIT | `::: note` 容器块 |
| **markdown-it-mark** | v4.0.0，<https://github.com/markdown-it/markdown-it-mark> | MIT | `==高亮==` |
| **markdown-it-ins** | v4.0.0，<https://github.com/markdown-it/markdown-it-ins> | MIT | `++插入++` |
| **markdown-it-emoji** | v3.1.0，<https://github.com/markdown-it/markdown-it-emoji> | MIT | `:emoji:` 短代码 |
| **markdown-it-multimd-table** | v4.2.3，<https://github.com/redbug312/markdown-it-multimd-table> | MIT | 合并单元格表格 |
| **markdown-it-abbr** | v2.0.0，<https://github.com/markdown-it/markdown-it-abbr> | MIT | `*[缩写]: 全称` |
| **Temml** | v0.14.0，<https://github.com/ronkok/Temml> | MIT | LaTeX → MathML（外置在 `android-app/app/src/main/assets/md/`，可选） |
| **mhtml2html** | v3.0.0，<https://github.com/msindwan/mhtml2html> | MIT | 离线网页（MHT）转 HTML |

> 说明：`mhtml2html` 在仓库里是 Node 包，本项目只取其纯转换逻辑内联，去掉了 `require('quoted-printable')` / `require('base-64')` 依赖，改为内置实现；接口与行为保持一致，未改变其许可义务。

---

## mp4box.js — BSD 3-Clause

```
Copyright (c) 2012. Telecom ParisTech/TSI/MM/GPAC Cyril Concolato
All rights reserved.

Redistribution and use in source and binary forms, with or without
modification, are permitted provided that the following conditions are met:
    * Redistributions of source code must retain the above copyright
      notice, this list of conditions and the following disclaimer.
    * Redistributions in binary form must reproduce the above copyright
      notice, this list of conditions and the following disclaimer in the
      documentation and/or other materials provided with the distribution.
    * Neither the name of the copyright holder nor the
      names of its contributors may be used to endorse or promote products
      derived from this software without specific prior written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL <COPYRIGHT HOLDER> BE LIABLE FOR ANY
DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND
ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

## marked — MIT

```
Copyright (c) 2011-2024, Christopher Jeffrey
https://github.com/markedjs/marked

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

## mhtml2html — MIT

```
Copyright (c) 2016 Mayank Sindwani
https://github.com/msindwan/mhtml2html

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in
all copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
THE SOFTWARE.
```

## 其余 markdown-it 插件 — MIT

以下包均为 MIT，版权归各自作者（仓库链接见上表），许可正文与上方 MIT 相同：

`markdown-it-attrs` / `markdown-it-container` / `markdown-it-mark` / `markdown-it-ins` / `markdown-it-emoji` / `markdown-it-multimd-table` / `markdown-it-abbr`

## Temml — MIT

```
Copyright (c) Ron Kok
https://github.com/ronkok/Temml

（MIT 正文同上）
```

## markdown-it 及插件 — MIT / ISC

`markdown-it`、`markdown-it-footnote`、`markdown-it-deflist`、`markdown-it-sub`、`markdown-it-sup` 使用与上面相同的 MIT 文本，版权行为：

```
Copyright (c) Vitaly Puzrin, Alex Kocharin  (markdown-it)
Copyright (c) Vitaly Puzrin                 (markdown-it-footnote / -deflist / -sub / -sup)
```

`markdown-it-task-lists` 使用 ISC：

```
Copyright (c) Revin Guillen
https://github.com/revin/markdown-it-task-lists

Permission to use, copy, modify, and/or distribute this software for any
purpose with or without fee is hereby granted, provided that the above
copyright notice and this permission notice appear in all copies.

THE SOFTWARE IS PROVIDED "AS IS" AND THE AUTHOR DISCLAIMS ALL WARRANTIES
WITH REGARD TO THIS SOFTWARE INCLUDING ALL IMPLIED WARRANTIES OF
MERCHANTABILITY AND FITNESS. IN NO EVENT SHALL THE AUTHOR BE LIABLE FOR ANY
SPECIAL, DIRECT, INDIRECT, OR CONSEQUENTIAL DAMAGES OR ANY DAMAGES
WHATSOEVER RESULTING FROM LOSS OF USE, DATA OR PROFITS, WHETHER IN AN ACTION
OF CONTRACT, NEGLIGENCE OR OTHER TORTIOUS ACTION, ARISING OUT OF OR IN
CONNECTION WITH THE USE OR PERFORMANCE OF THIS SOFTWARE.
```
