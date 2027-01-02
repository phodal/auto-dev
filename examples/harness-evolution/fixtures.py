"""Fixed public inputs. Hidden tests are fingerprinted locally and never sent to a model."""

from hashlib import sha256

from autodev import HERE, Task, digest, read_tree
from historical import FIXES, sources

ORDER = HERE.parent / "order-checks"
ORDERS = ("bundle-share", "return-settle", "stack-rebate", "order-checks")
CASES = (*ORDERS, *FIXES)
NOTE = "\n本次没有 shell 权限，请在工作区直接完成修复，简要说明变更和未能验证的部分。"


def fixture(name):
    if name in FIXES:
        prompt = (HERE / "cases" / name / "task.md").read_text().strip()
        return Task(name, prompt + NOTE, sources(name), "context-engine")
    if name == "order-checks":
        prompt = (
            "请阅读 README.md，修复价格解析、订单报价和输入校验。保持原有函数接口，"
            "只修改 src/money.mjs 和 src/order.mjs，保留其他文件原样。"
        )
        source = read_tree(ORDER / "fixture")
        # Retain the public specification, with all test code withheld.
        del source["order.check.mjs"]
        source["README.md"] = source["README.md"].replace("运行 `node --test order.check.mjs`。", "")
    else:
        if name not in CASES:
            raise ValueError("未知任务")
        case = HERE / "cases" / name
        prompt = (case / "task.md").read_text().strip()
        source = read_tree(case / "workspace")
    if set(source) != (
        {"README.md", "src/order.mjs", "src/money.mjs"}
        if name == "order-checks"
        else {"SPEC.md", "src/solution.mjs"}
    ):
        raise ValueError("公开材料清单变化")
    return Task(name, prompt + NOTE, source)


def checks(name):
    if name in FIXES:
        return [(HERE / "cases" / name / "judge.kt", 12)]
    if name == "order-checks":
        return [(ORDER / "fixture/order.check.mjs", 18), (ORDER / "edge.check.mjs", 11)]
    if name not in CASES:
        raise ValueError("未知任务")
    return [(HERE / "cases" / name / "judge.check.mjs", 12)]


def fingerprint(name):
    return digest([(f.name, sha256(f.read_bytes()).hexdigest(), count) for f, count in checks(name)])
