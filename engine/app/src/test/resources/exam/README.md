# 知识库的考卷

第 165 点。每个文件夹是一套考卷：里面的 `.md` 是文档，第一行是标题；`questions.yaml` 是题目，写明谁能看哪份文档（`acl`）。格式写在 `Exam.java`，成绩和考法见[成绩单](../../../../../../docs/verification/knowledge-exam.md)。

- **内容都是编的：** 公司、人名、产品和数字都不是真的，只有下面这一份不是。
- **`policies/model-work-rules.md`：** 出典：厚生労働省「モデル就業規則」（令和8年12月版），<https://www.mhlw.go.jp/stf/seisakunitsuite/bunya/koyou_roudou/roudoukijun/zigyonushi/model/index.html>。从 Word 转成 Markdown，去掉了目录和空白，是加工过的，不是厚生劳动省发布的原样。按「公共データ利用規約（第1.0版）」使用。
- **`vectors.tsv`：** 文档和练习题的向量，由 `RecordedVectors` 录下来，测试不用花钱。正式题的向量不放进来。
