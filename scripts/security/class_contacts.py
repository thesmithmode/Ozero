"""Locate Kotlin string reference arrays that can resemble an email after stripping NULs.

JVMS 4.7.16.1. Never suppress raw matches or constant pool text.
Unrecognised or incomplete structures return no ranges.
"""

POOL_WIDTHS = {
    3: 4, 4: 4, 5: 8, 6: 8, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4,
    12: 4, 15: 3, 16: 2, 17: 4, 18: 4, 19: 2, 20: 2,
}


class Reader:
    def __init__(self, data, start=0, stop=None):
        self.data = data
        self.offset = start
        self.stop = len(data) if stop is None else stop

    def take(self, length):
        start = self.offset
        self.offset += length
        if self.offset > self.stop:
            raise ValueError
        return self.data[start:self.offset]

    def number(self, width=2):
        return int.from_bytes(self.take(width), "big")

    def finish(self):
        if self.offset != self.stop:
            raise ValueError


class ClassMetadata:
    def __init__(self):
        self.strings = {}
        self.integers = set()
        self.classes = set()
        self.ranges = []

    def constants(self, reader):
        count = reader.number()
        index = 1
        while index < count:
            tag = reader.number(1)
            if tag == 1:
                self.strings[index] = reader.take(reader.number())
            else:
                reader.take(POOL_WIDTHS[tag])
                if tag == 3:
                    self.integers.add(index)
                if tag == 7:
                    self.classes.add(index)
                if tag in (5, 6):
                    index += 1
            index += 1
        if index != count:
            raise ValueError

    def attributes(self, reader):
        for _ in range(reader.number()):
            name = self.strings[reader.number()]
            length = reader.number(4)
            start = reader.offset
            reader.take(length)
            yield name, Reader(reader.data, start, reader.offset)

    def annotations(self, reader):
        for _ in range(reader.number()):
            if self.strings[reader.number()] == b"Lkotlin/Metadata;":
                self.metadata(reader)
            else:
                self.skip_pairs(reader, 0)
        reader.finish()

    def skip_pairs(self, reader, depth):
        for _ in range(reader.number()):
            self.strings[reader.number()]
            self.skip_value(reader, depth)

    def skip_value(self, reader, depth):
        if depth > 8:
            raise ValueError
        tag = reader.take(1)
        if tag == b"[":
            for _ in range(reader.number()):
                self.skip_value(reader, depth + 1)
        elif tag == b"@":
            self.strings[reader.number()]
            self.skip_pairs(reader, depth + 1)
        elif tag == b"e":
            self.strings[reader.number()]
            self.strings[reader.number()]
        elif tag in (b"s", b"c"):
            self.strings[reader.number()]
        elif tag in b"BCDFIJSZ":
            reader.take(2)
        else:
            raise ValueError

    def metadata(self, reader):
        for _ in range(reader.number()):
            name = self.strings[reader.number()]
            if name in (b"d1", b"d2", b"mv", b"bv"):
                self.array(reader, name in (b"d1", b"d2"))
            elif name in (b"k", b"xi", b"xs", b"pn"):
                self.reference(reader, name in (b"xs", b"pn"))
            else:
                raise ValueError

    def array(self, reader, strings):
        if reader.take(1) != b"[":
            raise ValueError
        count = reader.number()
        start = reader.offset
        for _ in range(count):
            self.reference(reader, strings)
        if strings:
            self.ranges.append((start, reader.offset))

    def reference(self, reader, string):
        tag = reader.take(1)
        index = reader.number()
        if string:
            if tag != b"s" or index not in self.strings:
                raise ValueError
        elif tag != b"I" or index not in self.integers:
            raise ValueError

    def members(self, reader):
        for _ in range(reader.number()):
            reader.take(2)
            if reader.number() not in self.strings or reader.number() not in self.strings:
                raise ValueError
            for _ in self.attributes(reader):
                pass

    def read(self, reader):
        if reader.take(4) != b"\xca\xfe\xba\xbe":
            raise ValueError
        reader.take(4)
        self.constants(reader)
        reader.take(2)
        if reader.number() not in self.classes or reader.number() not in self.classes | {0}:
            raise ValueError
        for _ in range(reader.number()):
            if reader.number() not in self.classes:
                raise ValueError
        self.members(reader)
        self.members(reader)
        for name, value in self.attributes(reader):
            if name == b"RuntimeVisibleAnnotations":
                self.annotations(value)
        reader.finish()


def numeric_ranges(data):
    metadata = ClassMetadata()
    try:
        metadata.read(Reader(data))
    except (KeyError, ValueError):
        return ()
    # Translate byte positions to offsets in the NUL-stripped scan, in one pass.
    ranges = []
    previous = removed = 0
    for start, end in metadata.ranges:
        removed += data.count(b"\x00", previous, start)
        left = start - removed
        removed += data.count(b"\x00", start, end)
        ranges.append((left, end - removed))
        previous = end
    return ranges
