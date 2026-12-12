import json
import sys


def unique_fields(pairs):
    if len(dict(pairs)) != len(pairs):
        raise ValueError("duplicate evaluator receipt field")
    return dict(pairs)


def verify(code, output):
    try:
        receipt = json.loads(output, object_pairs_hook=unique_fields)
        passed, total = receipt["passed"], receipt["total"]
        return (type(total) is int and type(passed) is int and 0 <= passed <= total
                and 0 < total <= 2**53 - 1 and set(receipt) == {"passed", "total"}
                and code == (0 if passed == total else 1))
    except (KeyError, TypeError, ValueError):
        return False


if __name__ == "__main__":
    sys.exit(0 if verify(int(sys.argv[1]), sys.argv[2]) else 1)
