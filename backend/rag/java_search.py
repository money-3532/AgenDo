"""Private worker for the Java backend. No HTTP server or SQLite connection."""

import json
import sys
from pathlib import Path

from agendo import chunk, embed, retrieve


def search(request):
    rows = []
    for document in request["documents"]:
        pages = [
            (number, fragment["text"])
            for number, fragment in enumerate(document["fragments"], start=1)
        ]
        blocks = chunk.chunk_pages(pages)
        for block in blocks:
            rows.append({
                **block,
                "id": len(rows) + 1,
                "asset_id": document["id"],
                "display_name": document["displayName"],
                "purpose": document["purpose"],
                "keywords": document["keywords"],
            })

    if rows:
        vectors = embed.get_embedder().embed([row["text"] for row in rows])
        for row, vector in zip(rows, vectors, strict=True):
            row["vec"] = vector.astype("float32").tobytes()

    result = retrieve.search_rows(rows, request["query"], top_k=10)
    documents = {document["id"]: document for document in request["documents"]}
    return [
        {
            "id": hit["assetId"],
            "location": documents[hit["assetId"]]["fragments"][hit["page"] - 1]["location"],
            "excerpt": hit["excerpt"][:600],
        }
        for hit in result["hits"]
    ]


if __name__ == "__main__":
    request = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    Path(sys.argv[2]).write_text(json.dumps(search(request), ensure_ascii=False), encoding="utf-8")
