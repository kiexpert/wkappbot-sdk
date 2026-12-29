"""Pure UI XML helpers used by the real public-speech QA."""
import xml.etree.ElementTree as ET


def centre_of(xml, tag):
    """Centre of the first node whose test tag is `tag`, or None."""
    for node in ET.fromstring(xml).iter("node"):
        if node.get("resource-id", "").split("/")[-1] == tag:
            left, top, right, bottom = map(int, node.get("bounds").replace("][", ",").strip("[]").split(","))
            return (left + right) // 2, (top + bottom) // 2
    return None


def nodes(xml):
    """(test tag, text, centre) of every node."""
    for node in ET.fromstring(xml).iter("node"):
        left, top, right, bottom = map(int, node.get("bounds").replace("][", ",").strip("[]").split(","))
        yield node.get("resource-id", "").split("/")[-1], node.get("text", ""), ((left + right) // 2, (top + bottom) // 2)


def redacted(xml):
    """The same UI tree with every text reduced to its length."""
    tree = ET.fromstring(xml)
    for node in tree.iter("node"):
        for name in ("text", "content-desc"):
            if node.get(name):
                node.set(name, "len=%d" % len(node.get(name)))
    return ET.tostring(tree, encoding="unicode")
