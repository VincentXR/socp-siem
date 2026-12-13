package com.socp.search.config.parser;

import java.util.Map;

/** A JSON parser that can inspect the same decoded object as other format recognizers. */
interface JsonObjectParser extends EventParser {
    Map<String, String> parseObject(Map<String, Object> object);
}
