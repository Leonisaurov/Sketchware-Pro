#!/usr/bin/env python3
import hashlib
import sys
from pathlib import Path


EXPECTED_SHA256 = {
    "KeepInfo.java": "7e367e0d0ddbb7b034620d1e0c5e1ac7b5515d3d004c91adfd47dd12eec00c91",
    "KeepInfoCollection.java": "524aa19e3366a7d8158f6633493d8aed10143692dc6c14edcb13d8a9d9bd13cd",
}


def replace_once(text: str, old: str, new: str, description: str) -> str:
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly one {description} anchor, found {count}")
    return text.replace(old, new, 1)


def transform_keep_info(text: str) -> str:
    text = replace_once(
        text,
        "    final Set<KeepReason> reasons = new HashSet<>();",
        "    Set<KeepReason> reasons = Collections.emptySet();",
        "lazy reasons field",
    )
    text = replace_once(
        text,
        """    public Set<KeepReason> getReasons() {
      return reasons;
    }
""",
        """    private Set<KeepReason> mutableReasons() {
      if (reasons == Collections.<KeepReason>emptySet()) {
        reasons = new HashSet<>();
      }
      return reasons;
    }

    public Set<KeepReason> getReasons() {
      return mutableReasons();
    }

    Set<KeepReason> getReasonsOrEmpty() {
      return reasons;
    }
""",
        "mutable and non-materializing reason accessors",
    )
    text = replace_once(
        text,
        """    public J addReason(KeepReason reason) {
      reasons.add(reason);
      return self();
    }
""",
        """    public J addReason(KeepReason reason) {
      mutableReasons().add(reason);
      return self();
    }
""",
        "add reason",
    )
    text = replace_once(
        text,
        "      reasons.addAll(joiner.reasons);",
        """      if (!joiner.reasons.isEmpty()) {
        mutableReasons().addAll(joiner.reasons);
      }""",
        "merge reasons",
    )
    text = replace_once(
        text,
        "!getReasons().isEmpty()",
        "!getReasonsOrEmpty().isEmpty()",
        "non-materializing keep-reason assertion",
    )
    return text


def transform_keep_info_collection(text: str) -> str:
    text = replace_once(
        text,
        "joiner.getReasons().isEmpty()",
        "joiner.getReasonsOrEmpty().isEmpty()",
        "read-only empty check",
    )
    text = replace_once(
        text,
        "for (KeepReason reason : joiner.getReasons()) {",
        "for (KeepReason reason : joiner.getReasonsOrEmpty()) {",
        "read-only reason iteration",
    )
    return text


def main() -> None:
    if len(sys.argv) != 3:
        raise SystemExit(
            "Usage: instrument-keepinfo-lazy-reasons.py <pinned-r8-shaking-source-dir> <new-source-dir>"
        )

    source_dir = Path(sys.argv[1])
    output_dir = Path(sys.argv[2])
    if source_dir.resolve() == output_dir.resolve():
        raise SystemExit("Refusing to modify the pinned R8 source checkout")
    output_dir.mkdir(parents=True, exist_ok=True)

    for name in EXPECTED_SHA256:
        source = source_dir / name
        data = source.read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        if digest != EXPECTED_SHA256[name]:
            raise SystemExit(f"Unexpected {name} source SHA-256: {digest}")
        text = data.decode("utf-8")
        if name == "KeepInfo.java":
            text = transform_keep_info(text)
        else:
            text = transform_keep_info_collection(text)
        destination = output_dir / name
        destination.write_text(text, encoding="utf-8")
        print(f"{name}_SOURCE_SHA256={digest}")
        print(f"{name}_CANDIDATE_SHA256={hashlib.sha256(text.encode('utf-8')).hexdigest()}")


if __name__ == "__main__":
    main()