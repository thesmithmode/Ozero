def reject_duplicate_keys(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise HelperError("JSON contains duplicate fields")
        result[key] = value
    return result


def reject_json_constant(_):
    raise HelperError("JSON contains an unsupported value")


def parse_json_bytes(data, size_limit):
    if len(data) > size_limit:
        raise HelperError("JSON input is too large")
    try:
        return json.loads(
            data.decode("utf-8", "strict"),
            object_pairs_hook=reject_duplicate_keys,
            parse_constant=reject_json_constant,
        )
    except (UnicodeDecodeError, json.JSONDecodeError, RecursionError):
        raise HelperError("JSON input is invalid") from None


