"""RAG 纯函数单测（不依赖 HTTP / MySQL / LLM）。

    python tools/test_rag_units.py
    python -m unittest tools.test_rag_units -v
"""
from __future__ import annotations

import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

BACKEND_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BACKEND_DIR))

from agendo import answer, config, embed, llm_filter, localenv, retrieve, sources  # noqa: E402
import java_search  # noqa: E402


def row(chunk_id: int, text: str, *, page: int, kind: str, asset_id: int = 1,
        display_name: str = "场馆运营手册", purpose: str = "2026 版场馆运营规范",
        file_name: str = "", keywords: list[str] | None = None) -> dict:
    return {
        "id": chunk_id,
        "asset_id": asset_id,
        "display_name": display_name,
        "file_name": file_name,
        "purpose": purpose,
        "keywords": ["场馆运营", "开放时间"] if keywords is None else keywords,
        "heading_path": None,
        "kind": kind,
        "page_from": page,
        "page_to": page,
        "text": text,
        "vec": embed.get_embedder().embed_one(text).astype("float32").tobytes(),
    }


class UploadSourceTest(unittest.TestCase):
    def test_upload_rows_are_transient(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "note.txt"
            path.write_text("1. 报名截止 2099-09-12。\n2. 集合地点东门。\n", encoding="utf-8")
            rows = sources.rows_from_upload(
                {"path": str(path), "media_type": "text/plain", "file_name": "note.txt"}
            )
            self.assertTrue(rows)
            self.assertTrue(all(r["asset_id"] == 0 and r["id"] < 0 for r in rows))
            result = retrieve.search_rows(rows, "报名截止")
            self.assertTrue(result["hits"])
            self.assertEqual(result["hits"][0]["displayName"], "note.txt")

    def test_selected_ask_carries_scope(self):
        hit = {
            "assetId": 7,
            "displayName": "场馆运营手册",
            "page": 2,
            "chunkId": 11,
            "excerpt": "2. 闭馆时间为每日 21:30。",
            "score": 0.6,
            "purpose": "2026 版场馆运营规范",
        }
        with mock.patch.object(answer, "search", return_value={"hits": [hit], "scope": {"mode": "selected"}}) as search, \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", ""):
            result = answer.ask("account", "几点闭馆", asset_ids=[7])
        self.assertEqual(search.call_args.kwargs["asset_ids"], [7])
        self.assertEqual(result["citations"][0]["source"], "selected")
        self.assertEqual(result["scope"]["mode"], "selected")

    def test_upload_citation_points_to_upload(self):
        hit = {
            "assetId": 0,
            "displayName": "note.txt",
            "page": 1,
            "chunkId": -1,
            "excerpt": "1. 报名截止 2099-09-12。",
            "score": 0.5,
            "purpose": "",
        }
        with mock.patch.object(answer, "search", return_value={"hits": [hit]}) as search, \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", ""):
            result = answer.ask("account", "报名截止哪天", upload_id="u1")
        self.assertEqual(search.call_args.kwargs["upload_id"], "u1")
        self.assertEqual(result["citations"][0]["source"], "upload")
        self.assertEqual(result["citations"][0]["uploadId"], "u1")


class EvidenceExpansionTest(unittest.TestCase):
    def test_hit_chunk_first_then_other_chunks(self):
        rows = [
            row(1, "1. 领取三脚架须出示登记回执。", page=1, kind="clause", asset_id=7),
            row(2, "2. 归还三脚架时须附借用确认单。", page=2, kind="clause", asset_id=7),
        ]
        hit = {
            "assetId": 7, "displayName": "观测器材借还手册", "page": 2, "chunkId": 2,
            "excerpt": "2. 归还三脚架时须附借用确认单。", "score": 0.6, "purpose": "",
        }
        with mock.patch.object(answer, "scope_rows", return_value=rows):
            expanded = answer._expand_scope_hits("account", [hit], asset_ids=[7], upload_id=None)
        self.assertEqual([item["chunkId"] for item in expanded], [2, 1])
        self.assertEqual([item["page"] for item in expanded], [2, 1])

    def test_every_hit_keeps_its_matched_chunk_before_extras(self):
        rows = [
            row(i, f"旧版第 {i} 条。", page=i, kind="clause", asset_id=7,
                display_name="报销制度", purpose="旧版", file_name="2024年报销制度.pdf")
            for i in range(1, 9)
        ]
        rows.append(
            row(9, "新版第 1 条。", page=1, kind="clause", asset_id=8,
                display_name="报销制度", purpose="新版", file_name="2026年报销制度.pdf")
        )
        hits = [
            {"assetId": 7, "displayName": "报销制度", "purpose": "旧版", "fileName": "2024年报销制度.pdf",
             "page": 3, "chunkId": 3, "excerpt": "旧版第 3 条。", "score": 0.6},
            {"assetId": 8, "displayName": "报销制度", "purpose": "新版", "fileName": "2026年报销制度.pdf",
             "page": 1, "chunkId": 9, "excerpt": "新版第 1 条。", "score": 0.59},
        ]
        with mock.patch.object(answer, "scope_rows", return_value=rows):
            expanded = answer._expand_scope_hits("account", hits, asset_ids=None, upload_id=None)
        self.assertEqual([item["assetId"] for item in expanded[:2]], [7, 8])
        self.assertEqual([item["chunkId"] for item in expanded[:2]], [3, 9])
        self.assertEqual(len(expanded), 8)


class LocalEnvTest(unittest.TestCase):
    def test_loads_quotes_export_and_keeps_process_env(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / ".env"
            path.write_text(
                "FOO=bar\n# comment\nexport BAR=\"baz qux\"\nQUOTED='single'\nBAD LINE\nEMPTY=\n",
                encoding="utf-8",
            )
            env = {"FOO": "existing"}
            loaded = localenv.load_env_file(path, env)
            self.assertEqual(env["FOO"], "existing")
            self.assertNotIn("FOO", loaded)
            self.assertEqual(env["BAR"], "baz qux")
            self.assertEqual(env["QUOTED"], "single")
            self.assertEqual(env["EMPTY"], "")
            self.assertEqual(loaded["BAR"], "baz qux")

    def test_missing_file_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            env: dict[str, str] = {}
            self.assertEqual(localenv.load_env_file(Path(tmp) / "missing.env", env), {})
            self.assertEqual(env, {})


class HistoryTest(unittest.TestCase):
    def test_rejects_bad_shape(self):
        with self.assertRaises(ValueError):
            answer.normalize_history("not-a-list")
        with self.assertRaises(ValueError):
            answer.normalize_history([{"role": "system", "content": "x"}])
        with self.assertRaises(ValueError):
            answer.normalize_history([{"role": "user", "content": 42}])

    def test_keeps_only_valid_recent_messages(self):
        history = [
            {"role": "user", "content": "一"},
            {"role": "assistant", "content": "二"},
            {"role": "user", "content": "  "},
            {"role": "assistant", "content": "三"},
        ]
        self.assertEqual(
            answer.normalize_history(history),
            [
                {"role": "user", "content": "一"},
                {"role": "assistant", "content": "二"},
                {"role": "assistant", "content": "三"},
            ],
        )


class RuleRewriteTest(unittest.TestCase):
    def test_year_switch_replaces_version_without_redundant_tail(self):
        history = [{"role": "user", "content": "场馆运营手册 2026 版规定的闭馆时间是几点"}]
        self.assertEqual(
            answer._rule_rewrite("那 2024 版呢", history),
            "场馆运营手册 2024 版规定的闭馆时间是几点",
        )

    def test_year_switch_keeps_new_content(self):
        history = [{"role": "user", "content": "2026 版手册规定的闭馆时间是几点"}]
        rewritten = answer._rule_rewrite("那 2024 版的退票时间呢", history)
        self.assertIn("2024", rewritten)
        self.assertIn("退票时间", rewritten)

    def test_pronoun_merges_previous_question(self):
        history = [{"role": "user", "content": "器材清单里录音笔有几支"}]
        self.assertEqual(answer._rule_rewrite("对讲机呢", history), "器材清单里录音笔有几支 对讲机呢")

    def test_standalone_question_untouched(self):
        history = [{"role": "user", "content": "器材清单里录音笔有几支"}]
        query = "2026 年消防演练多久组织一次，记录保存在哪里"
        self.assertEqual(answer._rule_rewrite(query, history), query)


class CitationTest(unittest.TestCase):
    def test_valid_citation_numbers(self):
        self.assertTrue(answer._valid_citations("闭馆时间为 21:30 [1]。", 2))
        self.assertTrue(answer._valid_citations("21:30 [1]，22:00 [2]。", 2))

    def test_missing_or_out_of_range_citation(self):
        self.assertFalse(answer._valid_citations("闭馆时间为 21:30。", 2))
        self.assertFalse(answer._valid_citations("闭馆时间为 21:30 [3]。", 2))
        self.assertFalse(answer._valid_citations("   ", 2))

    def test_support_ratio(self):
        citations = [{"excerpt": "2. 闭馆时间为每日 21:30。"}]
        self.assertEqual(answer._support_ratio("闭馆时间为每日 21:30 [1]。", citations), 1.0)
        self.assertEqual(answer._support_ratio("园区停车位充足，收费标准按小时计算 [1]。", citations), 0.0)

    def test_support_ratio_without_sentences(self):
        self.assertEqual(answer._support_ratio("好 [1]", []), 1.0)

    def test_absence_sentences_are_not_penalized(self):
        citations = [{"excerpt": "2. 采购表不用于领取、借还或登记器材。"}]
        text = "资料库中没有找到双筒望远镜的借还说明 [1]。"
        self.assertEqual(answer._support_ratio(text, citations), 1.0)

    def test_clarification_marker(self):
        self.assertEqual(answer._clarification_from_text("需要澄清：你是访客还是志愿者？"), "你是访客还是志愿者？")
        self.assertIsNone(answer._clarification_from_text("需要，志愿者 07:45 签到 [1]。"))


class ClarificationTest(unittest.TestCase):
    def _hits(self) -> list[dict]:
        return [
            {"assetId": 1, "displayName": "观测活动值班表", "purpose": "晨场值班入口和负责组",
             "page": 1, "chunkId": 1, "excerpt": "晨场", "score": 0.6},
            {"assetId": 2, "displayName": "观测活动值班表", "purpose": "夜场值班入口和负责组",
             "page": 1, "chunkId": 2, "excerpt": "夜场", "score": 0.59},
        ]

    def test_same_name_returns_clarification(self):
        with mock.patch.object(answer, "search", return_value={"hits": self._hits(), "requiresChoice": True}), \
             mock.patch.object(answer, "scope_rows", return_value=[]):
            result = answer.ask("account", "值班在哪里签到")
        self.assertEqual(result["generator"], "clarify")
        self.assertTrue(result["requiresChoice"])
        self.assertIn("晨场", result["answer"])
        self.assertIn("夜场", result["answer"])
        self.assertEqual(result["citations"], [])

    def test_llm_role_question_returns_clarification(self):
        hit = {"assetId": 3, "displayName": "开放日工作人员手册", "purpose": "工作人员和志愿者报到",
               "page": 1, "chunkId": 3, "excerpt": "工作人员与志愿者 07:45 签到。", "score": 0.6}
        with mock.patch.object(answer, "search", return_value={"hits": [hit]}), \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(answer, "_llm_answer", return_value="需要澄清：你是校外访客、志愿者还是工作人员？"):
            result = answer.ask("account", "开放日我需要去服务台签到吗")
        self.assertEqual(result["generator"], "clarify")
        self.assertEqual(result["clarification"], "你是校外访客、志愿者还是工作人员？")
        self.assertEqual(result["citations"], [])

    def test_clarification_lists_file_names(self):
        hits = [
            {"assetId": 1, "displayName": "报销制度", "purpose": "旧版", "fileName": "2024年报销制度.pdf",
             "page": 1, "chunkId": 1, "excerpt": "旧版规定", "score": 0.6},
            {"assetId": 2, "displayName": "报销制度", "purpose": "新版", "fileName": "2026年报销制度.pdf",
             "page": 1, "chunkId": 2, "excerpt": "新版规定", "score": 0.59},
        ]
        with mock.patch.object(answer, "search", return_value={"hits": hits, "requiresChoice": True}), \
             mock.patch.object(answer, "scope_rows", return_value=[]):
            result = answer.ask("account", "报销制度怎么规定")
        self.assertEqual(result["generator"], "clarify")
        self.assertIn("2024年报销制度.pdf", result["answer"])
        self.assertIn("2026年报销制度.pdf", result["answer"])
        self.assertEqual(result["choices"][0]["fileName"], "2024年报销制度.pdf")

    def test_comparison_without_llm_uses_both_versions_in_extractive_fallback(self):
        hits = [
            {"assetId": 1, "displayName": "报销制度", "purpose": "旧版", "fileName": "2024年报销制度.pdf",
             "page": 1, "chunkId": 1, "excerpt": "员工须在费用发生后 30 日内提交报销材料。", "score": 0.6},
            {"assetId": 2, "displayName": "报销制度", "purpose": "新版", "fileName": "2026年报销制度.pdf",
             "page": 1, "chunkId": 2, "excerpt": "员工须在费用发生后 15 日内提交报销材料。", "score": 0.59},
        ]
        with mock.patch.object(answer, "search", return_value={"hits": hits, "requiresChoice": True}), \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", ""):
            result = answer.ask("account", "对比新旧报销制度的区别")
        self.assertEqual(result["generator"], "extractive")
        self.assertIn("30", result["answer"])
        self.assertIn("15", result["answer"])
        self.assertIn("2024年报销制度.pdf", result["answer"])
        self.assertIn("2026年报销制度.pdf", result["answer"])

    def test_comparison_request_is_answered_instead_of_asking_for_a_choice(self):
        hits = [
            {"assetId": 1, "displayName": "报销制度", "purpose": "旧版", "fileName": "2024年报销制度.pdf",
             "page": 1, "chunkId": 1, "excerpt": "旧版：员工须在费用发生后 30 日内提交发票。", "score": 0.6},
            {"assetId": 2, "displayName": "报销制度", "purpose": "新版", "fileName": "2026年报销制度.pdf",
             "page": 1, "chunkId": 2, "excerpt": "新版：员工须在费用发生后 15 日内提交发票。", "score": 0.59},
        ]
        with mock.patch.object(answer, "search", return_value={"hits": hits, "requiresChoice": True}), \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(answer, "_llm_answer",
                               return_value="旧版须在费用发生后 30 日内提交发票 [1]，新版为 15 日 [2]。"):
            result = answer.ask("account", "对比新旧报销制度的区别")
        self.assertEqual(result["generator"], "llm")
        self.assertIn("30", result["answer"])
        self.assertIn("15", result["answer"])
        self.assertNotIn("请先确认", result["answer"])


class ExcerptSelectionTest(unittest.TestCase):
    def test_citation_points_to_clause_not_title(self):
        rows = [
            row(1, "场馆运营手册（2026 版）", page=1, kind="heading"),
            row(2, "2. 闭馆时间为每日 21:30。", page=2, kind="clause"),
            row(3, "2. 灭火器每月检查一次，记录留存两年。", page=5, kind="clause"),
        ]
        result = retrieve.search_rows(rows, "场馆运营手册 2026 版规定的闭馆时间是几点")
        top = result["hits"][0]
        self.assertEqual(top["page"], 2)
        self.assertIn("21:30", top["excerpt"])
        self.assertEqual(top["purpose"], "2026 版场馆运营规范")

    def test_ambiguous_same_name_requires_choice(self):
        rows = [
            row(1, "场馆运营手册（2026 版）", page=1, kind="heading", asset_id=1),
            row(2, "5. 所有工作人员须在首次上岗前完成培训。", page=1, kind="clause", asset_id=1),
            row(3, "场馆运营手册（2024 版）", page=1, kind="heading", asset_id=2, purpose="2024 版场馆运营规范"),
            row(4, "4. 所有工作人员须在首次上岗前完成培训。", page=1, kind="clause", asset_id=2,
                purpose="2024 版场馆运营规范"),
        ]
        result = retrieve.search_rows(rows, "场馆运营手册要求工作人员上岗前做什么")
        self.assertEqual([h["assetId"] for h in result["hits"][:2]], [1, 2])
        self.assertTrue(result["requiresChoice"])

    def test_missing_year_refuses(self):
        rows = [row(1, "场馆运营手册（2026 版）", page=1, kind="heading")]
        result = retrieve.search_rows(rows, "2027 年场馆搬迁计划")
        self.assertEqual(result["hits"], [])
        self.assertEqual(result["reason"], "ENTITY_NOT_FOUND")


class LlmFilterTest(unittest.TestCase):
    @staticmethod
    def _result() -> dict:
        return {
            "hits": [
                {"assetId": 1, "displayName": "观测活动值班表", "purpose": "晨场值班入口", "excerpt": "晨场", "score": 0.53},
                {"assetId": 2, "displayName": "观测活动值班表", "purpose": "夜场值班入口", "excerpt": "夜场", "score": 0.53},
                {"assetId": 3, "displayName": "实验报告互评安排", "purpose": "互评分组", "excerpt": "互评", "score": 0.4},
            ]
        }

    def test_keeps_only_model_selected_candidates(self):
        with mock.patch.object(llm_filter.llm, "chat", return_value='{"keep":[2],"requiresChoice":false}'):
            result = llm_filter.filter_hits("夜班的值班表", self._result(), top_k=5)
        self.assertEqual([h["assetId"] for h in result["hits"]], [2])
        self.assertFalse(result["requiresChoice"])
        self.assertTrue(result["llmFiltered"])

    def test_empty_keep_marks_no_match(self):
        with mock.patch.object(llm_filter.llm, "chat", return_value='{"keep":[]}'):
            result = llm_filter.filter_hits("没有任何相关的", self._result(), top_k=5)
        self.assertEqual(result["hits"], [])
        self.assertEqual(result["reason"], "NO_RELEVANT_MATCH")

    def test_same_name_remaining_requires_choice(self):
        with mock.patch.object(llm_filter.llm, "chat", return_value='{"keep":[1,2]}'):
            result = llm_filter.filter_hits("观测活动值班表", self._result(), top_k=5)
        self.assertEqual([h["assetId"] for h in result["hits"]], [1, 2])
        self.assertTrue(result["requiresChoice"])

    def test_invalid_model_output_raises_for_fallback(self):
        with mock.patch.object(llm_filter.llm, "chat", return_value="not json"):
            with self.assertRaises(ValueError):
                llm_filter.filter_hits("值班表", self._result(), top_k=5)


class FileNameRetrievalTest(unittest.TestCase):
    def test_exact_original_filename_with_year_only_in_file_name(self):
        rows = [
            row(
                1, "发票抬头必须填写公司全称。", page=1, kind="clause",
                display_name="报销制度", purpose="公司报销规定",
                file_name="2026年报销制度.pdf", keywords=["报销"],
            )
        ]
        result = retrieve.search_rows(rows, "帮我找2026年报销制度.pdf")
        self.assertTrue(result["hits"])
        self.assertEqual(result["hits"][0]["assetId"], 1)
        self.assertEqual(result["hits"][0]["fileName"], "2026年报销制度.pdf")

    def test_title_in_brackets_matches_file_name(self):
        rows = [
            row(
                1, "发票抬头必须填写公司全称。", page=1, kind="clause",
                display_name="报销制度", purpose="公司报销规定",
                file_name="2026年报销制度.pdf", keywords=["报销"],
            )
        ]
        result = retrieve.search_rows(rows, "查《2026年报销制度》")
        self.assertTrue(result["hits"])
        self.assertEqual(result["hits"][0]["assetId"], 1)

    def test_old_and_new_version_files_are_both_returned(self):
        rows = [
            row(
                1, "员工须在费用发生后 30 日内提交报销材料。", page=1, kind="clause",
                asset_id=1, display_name="报销制度", purpose="旧版报销制度",
                file_name="2024年报销制度.pdf", keywords=["报销"],
            ),
            row(
                2, "员工须在费用发生后 15 日内提交报销材料。", page=1, kind="clause",
                asset_id=2, display_name="报销制度", purpose="新版报销制度",
                file_name="2026年报销制度.pdf", keywords=["报销"],
            ),
        ]
        result = retrieve.search_rows(rows, "对比新旧报销制度的区别")
        self.assertEqual({hit["assetId"] for hit in result["hits"]}, {1, 2})


class QueryExpansionTest(unittest.TestCase):
    @staticmethod
    def _document():
        return [
            row(
                1, "展位规格不得超过 2 米。", page=1, kind="clause",
                display_name="布展规范", purpose="展位搭建标准",
                file_name="布展标准.pdf", keywords=["布展"],
            )
        ]

    def test_semantic_paraphrase_recovers_target(self):
        with mock.patch.object(config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(config, "EMBED_PROVIDER", "hash"), \
             mock.patch.object(config, "QUERY_EXPANSION", "auto"), \
             mock.patch.object(retrieve.llm, "chat", return_value='["展位规格限制"]') as chat:
            result = retrieve.search_rows_expanded(self._document(), "哪份材料写了展板尺寸限制")
        self.assertEqual(result["hits"][0]["assetId"], 1)
        self.assertEqual(result["expandedQueries"], ["展位规格限制"])
        self.assertEqual(chat.call_count, 1)

    def test_missing_year_does_not_expand(self):
        with mock.patch.object(config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(config, "EMBED_PROVIDER", "hash"), \
             mock.patch.object(config, "QUERY_EXPANSION", "auto"), \
             mock.patch.object(retrieve.llm, "chat") as chat:
            result = retrieve.search_rows_expanded(self._document(), "2027 年展板尺寸限制")
        self.assertEqual(result["reason"], "ENTITY_NOT_FOUND")
        self.assertEqual(result["hits"], [])
        chat.assert_not_called()

    def test_exact_file_name_match_does_not_need_expansion(self):
        rows = [
            row(
                1, "发票抬头必须填写公司全称。", page=1, kind="clause",
                display_name="报销制度", purpose="公司报销规定",
                file_name="2026年报销制度.pdf", keywords=["报销"],
            )
        ]
        with mock.patch.object(config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(config, "EMBED_PROVIDER", "hash"), \
             mock.patch.object(config, "QUERY_EXPANSION", "auto"), \
             mock.patch.object(retrieve.llm, "chat") as chat:
            result = retrieve.search_rows_expanded(rows, "2026年报销制度.pdf")
        self.assertEqual(result["hits"][0]["assetId"], 1)
        chat.assert_not_called()


class AgentEvidenceTest(unittest.TestCase):
    def test_worker_returns_matching_file_and_extra_evidence(self):
        request = {
            "query": "发票抬头是什么",
            "documents": [
                {
                    "id": "1",
                    "displayName": "报销制度",
                    "fileName": "2026年报销制度.pdf",
                    "purpose": "公司报销规定",
                    "keywords": ["报销"],
                    "fragments": [
                        {"location": "第 1 页", "text": "发票抬头必须填写公司全称。"},
                        {"location": "第 2 页", "text": "发票须在费用发生后 15 日内提交。"},
                    ],
                }
            ],
        }
        with mock.patch.object(config, "LLM_BASE_URL", ""):
            hits = java_search.search(request)
        self.assertEqual([hit["id"] for hit in hits], ["1"])
        self.assertIn("发票抬头", hits[0]["excerpt"])

    def test_evidence_expands_other_chunks(self):
        rows = [
            {"id": 1, "page_from": 1, "kind": "clause", "text": "公司发票抬头为星海科技有限公司。"},
            {"id": 2, "page_from": 2, "kind": "clause", "text": "附件须加盖财务专用章。"},
        ]
        hit = {"chunkId": 2, "excerpt": "附件须加盖财务专用章。"}
        evidence = java_search._evidence(rows, hit, set(embed.analyze("发票抬头")), 4, 2400)
        self.assertIn("星海科技有限公司", evidence)
        self.assertIn("附件须加盖财务专用章", evidence)


class AskFallbackTest(unittest.TestCase):
    hit = {
        "assetId": 1,
        "displayName": "场馆运营手册",
        "page": 2,
        "chunkId": 2,
        "excerpt": "2. 闭馆时间为每日 21:30。",
        "score": 0.6,
        "purpose": "2026 版场馆运营规范",
    }

    def _ask(self, llm_text: str) -> dict:
        with mock.patch.object(answer, "search", return_value={"hits": [self.hit]}), \
             mock.patch.object(answer, "scope_rows", return_value=[]), \
             mock.patch.object(answer.config, "LLM_BASE_URL", "http://llm.invalid"), \
             mock.patch.object(answer, "_llm_answer", return_value=llm_text):
            return answer.ask("account", "几点闭馆")

    def test_keeps_grounded_llm_answer(self):
        result = self._ask("闭馆时间为每日 21:30 [1]。")
        self.assertEqual(result["generator"], "llm")
        self.assertIn("21:30", result["answer"])

    def test_falls_back_when_citation_missing(self):
        result = self._ask("闭馆时间是 21:30。")
        self.assertEqual(result["generator"], "extractive")
        self.assertIn("21:30", result["answer"])

    def test_falls_back_when_claim_unsupported(self):
        result = self._ask("园区停车位充足，收费标准按小时计算 [1]。")
        self.assertEqual(result["generator"], "extractive")
        self.assertIn("21:30", result["answer"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
