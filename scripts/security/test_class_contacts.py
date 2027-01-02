import struct

from check_artifacts import BLOCK_SIZE
from test_check_artifacts import ArtifactPrivacyFixture


def u2(value):
    return struct.pack(">H", value)


def u4(value):
    return struct.pack(">I", value)


def attribute(name, data):
    return u2(name) + u4(len(data)) + data


def class_bytes(contact=None, extra_attribute=False, annotated=False, encoded_lines=False):
    names = {
        1: b"Fixture", 3: b"java/lang/Object", 5: b"RuntimeVisibleAnnotations",
        6: b"Lkotlin/Metadata;", 7: b"d2", 8: b"Code", 9: b"run",
        10: b"()V", 11: b"LineNumberTable", 12: b"CustomAttribute",
        14: b"Lfixture/Annotation;", 15: b"value",
    }
    if contact is not None and not extra_attribute:
        names[13] = contact
    pool = []
    for index in range(1, 135):
        if index == 2:
            pool.append(b"\x07" + u2(1))
        elif index == 4:
            pool.append(b"\x07" + u2(3))
        else:
            value = names.get(index, b"value")
            pool.append(b"\x01" + u2(len(value)) + value)
    indices = (63, 64, 65, 46, 65, 66, 63)
    other = u2(14) + u2(1) + u2(15) + b"[" + u2(1) + b"s" + u2(15)
    annotations = u2(2) + other if annotated else u2(1)
    annotation = annotations + u2(6) + u2(1) + u2(7) + b"[" + u2(len(indices))
    annotation += b"".join(b"s" + u2(index) for index in indices)
    lines = ((45, 63), (69, 64), (97, 65), (111, 46), (120, 65), (129, 66), (134, 63))
    if not encoded_lines:
        lines = ((0, 12), (20, 14))
    line_table = u2(len(lines)) + b"".join(u2(pc) + u2(line) for pc, line in lines)
    code = b"\x00" * 135 + b"\xb1"
    code_attribute = u2(0) + u2(0) + u4(len(code)) + code + u2(0) + u2(1)
    code_attribute += attribute(11, line_table)
    method = u2(0x0009) + u2(9) + u2(10) + u2(1) + attribute(8, code_attribute)
    attributes = [attribute(5, annotation)]
    if extra_attribute:
        attributes.append(attribute(12, contact))
    return (b"\xca\xfe\xba\xbe" + u2(0) + u2(52) + u2(135) + b"".join(pool)
            + u2(0x0021) + u2(2) + u2(4) + u2(0) + u2(0) + u2(1) + method
            + u2(len(attributes)) + b"".join(attributes))


class ClassContactTest(ArtifactPrivacyFixture):
    def test_numeric_metadata_does_not_create_a_contact(self):
        target = self.root / "artifact.data"
        target.write_bytes(class_bytes())
        result = self.check("--diagnostics", target)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_utf16_contact_in_line_numbers_is_not_exempt(self):
        target = self.root / "fixture.class"
        target.write_bytes(class_bytes(encoded_lines=True))
        self.assert_blocked("--diagnostics", target, reason=b"Kind: EMAIL Encoding: NUL_STRIPPED")

    def test_other_runtime_annotation_before_kotlin_metadata(self):
        target = self.root / "fixture.class"
        target.write_bytes(class_bytes(annotated=True))
        result = self.check("--diagnostics", target)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_large_class_still_scans_all_attribute_bytes(self):
        target = self.root / "fixture.class"
        padding = b"\x00" * BLOCK_SIZE
        target.write_bytes(class_bytes(padding, extra_attribute=True))
        result = self.check("--diagnostics", target)
        self.assertEqual(0, result.returncode, result.stderr)
        contact = "private-name@contact.internal".encode("utf-16le")
        target.write_bytes(class_bytes(padding + contact, extra_attribute=True))
        self.assert_blocked("--diagnostics", target, reason=b"Kind: EMAIL Encoding: NUL_STRIPPED")

    def test_invalid_class_cannot_claim_numeric_metadata(self):
        target = self.root / "fixture.class"
        valid = class_bytes()
        for payload in (valid[:-1], valid + b"!", valid.replace(b"Lkotlin/Metadata;", b"Lkotlin/OtherTag;")):
            with self.subTest(length=len(payload)):
                target.write_bytes(payload)
                self.assert_blocked("--diagnostics", target, reason=b"Kind: EMAIL Encoding: NUL_STRIPPED")

    def test_real_contacts_are_blocked_even_near_numeric_metadata(self):
        contact = b"private-name@contact.internal"
        valid = class_bytes()
        cases = {
            "constant_pool": class_bytes(contact),
            "arbitrary_attribute": class_bytes(contact, extra_attribute=True),
            "malformed": valid[:4] + b"\x00\x00\x00\x34\xff\xff" + valid[10:] + contact,
            "truncated": valid[:-3] + contact,
            "adjacent": valid + contact,
        }
        target = self.root / "artifact.data"
        for name, payload in cases.items():
            with self.subTest(name=name):
                target.write_bytes(payload)
                result = self.check("--diagnostics", target)
                self.assertEqual(1, result.returncode, result.stderr)
                self.assertIn(b"CONTACT", result.stderr)
                self.assertNotIn(contact, result.stdout + result.stderr)
