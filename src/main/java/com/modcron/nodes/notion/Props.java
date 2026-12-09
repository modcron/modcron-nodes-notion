// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.notion;

import com.modcron.node.NodeError;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A page's properties, in the two forms the nodes use: as Notion gives them (each value in an
 * object named for its type) and as simple values (a title as text, a choice as its name ...).
 */
final class Props {
  private Props() {}

  /** The most characters Notion takes in one piece of text. */
  static final int TEXT_PIECE = 2000;

  /** The property types a value can be written to. */
  static final Set<String> WRITABLE =
      Set.of("title", "rich_text", "number", "checkbox", "select", "status", "multi_select", "date", "url", "email", "phone_number", "relation", "people", "files");

  /** Every type name Notion has for a property value. */
  static final Set<String> TYPES =
      Set.of(
          "title", "rich_text", "number", "checkbox", "select", "status", "multi_select", "date", "url", "email",
          "phone_number", "relation", "people", "files", "formula", "rollup", "created_time", "created_by",
          "last_edited_time", "last_edited_by", "unique_id", "verification", "button");

  // ---------------------------------------------------------------- reading

  /** The text of a rich text array (or title). */
  static String plain(JsonNode richText) {
    StringBuilder b = new StringBuilder();
    for (JsonNode t : richText) {
      b.append(t.path("plain_text").asString(t.path("text").path("content").asString("")));
    }
    return b.toString();
  }

  /** The title of a page: the text of its title property. */
  static String title(JsonNode page) {
    for (JsonNode p : page.path("properties")) {
      if ("title".equals(p.path("type").asString())) {
        return plain(p.path("title"));
      }
    }
    return "";
  }

  /** The title of a database. */
  static String databaseTitle(JsonNode database) {
    return plain(database.path("title"));
  }

  /** Every property of a page as a simple value, by name. */
  static ObjectNode simple(JsonNode properties) {
    ObjectNode out = Support.F.objectNode();
    properties.properties().forEach(e -> out.set(e.getKey(), simpleValue(e.getValue())));
    return out;
  }

  /** One property value as a simple value. */
  static JsonNode simpleValue(JsonNode p) {
    String type = p.path("type").asString("");
    JsonNode v = p.path(type);
    switch (type) {
      case "title", "rich_text" -> {
        return Support.F.stringNode(plain(v));
      }
      case "select", "status" -> {
        return v.isObject() ? v.path("name") : Support.F.nullNode();
      }
      case "multi_select" -> {
        ArrayNode a = Support.F.arrayNode();
        v.forEach(o -> a.add(o.path("name")));
        return a;
      }
      case "date" -> {
        return date(v);
      }
      case "people" -> {
        ArrayNode a = Support.F.arrayNode();
        for (JsonNode u : v) {
          ObjectNode o = a.addObject();
          o.set("id", u.path("id"));
          if (u.has("name")) {
            o.set("name", u.path("name"));
          }
        }
        return a;
      }
      case "relation" -> {
        ArrayNode a = Support.F.arrayNode();
        v.forEach(o -> a.add(o.path("id")));
        return a;
      }
      case "files" -> {
        ArrayNode a = Support.F.arrayNode();
        for (JsonNode f : v) {
          ObjectNode o = a.addObject();
          o.set("name", f.path("name"));
          String kind = f.path("type").asString("");
          o.set("url", f.path(kind).path("url"));
        }
        return a;
      }
      case "created_by", "last_edited_by" -> {
        return v.path("id");
      }
      case "formula" -> {
        String ft = v.path("type").asString("");
        return ft.equals("date") ? date(v.path("date")) : v.path(ft);
      }
      case "rollup" -> {
        String rt = v.path("type").asString("");
        if (rt.equals("date")) {
          return date(v.path("date"));
        }
        if (rt.equals("array")) {
          ArrayNode a = Support.F.arrayNode();
          v.path("array").forEach(item -> a.add(simpleValue(item)));
          return a;
        }
        return v.path(rt);
      }
      case "unique_id" -> {
        String prefix = v.path("prefix").asString("");
        return Support.F.stringNode((prefix.isEmpty() ? "" : prefix + "-") + v.path("number").asString(""));
      }
      case "number", "checkbox", "url", "email", "phone_number", "created_time", "last_edited_time" -> {
        return v;
      }
      default -> {
        return p; // verification, button and what Notion adds: as Notion gives it
      }
    }
  }

  private static JsonNode date(JsonNode d) {
    if (!d.isObject()) {
      return Support.F.nullNode();
    }
    if (d.path("end").isNull() || d.path("end").isMissingNode()) {
      if (d.path("time_zone").isNull() || d.path("time_zone").isMissingNode()) {
        return d.path("start");
      }
    }
    return d;
  }

  /**
   * A page as the nodes give it: {object, id, url, title, created_time, last_edited_time, archived,
   * parent, properties}, the properties as simple values or as Notion gives them.
   */
  static ObjectNode page(JsonNode page, boolean simple) {
    ObjectNode o = Support.F.objectNode();
    o.put("object", "page");
    o.set("id", page.path("id"));
    o.set("url", page.path("url"));
    o.put("title", title(page));
    o.set("created_time", page.path("created_time"));
    o.set("last_edited_time", page.path("last_edited_time"));
    o.set("archived", page.path("archived"));
    o.set("parent", page.path("parent"));
    o.set("properties", simple ? simple(page.path("properties")) : page.path("properties"));
    return o;
  }

  /** A database as the nodes give it (in a search). */
  static ObjectNode database(JsonNode db) {
    ObjectNode o = Support.F.objectNode();
    o.put("object", "database");
    o.set("id", db.path("id"));
    o.set("url", db.path("url"));
    o.put("title", databaseTitle(db));
    o.set("created_time", db.path("created_time"));
    o.set("last_edited_time", db.path("last_edited_time"));
    o.set("archived", db.path("archived"));
    o.set("parent", db.path("parent"));
    return o;
  }

  /** One result of a query or search as the nodes give it. */
  static JsonNode result(JsonNode r, boolean simple) {
    if ("database".equals(r.path("object").asString())) {
      return simple ? database(r) : r;
    }
    return simple ? page(r, true) : r;
  }

  /**
   * A short fingerprint of a page's properties, to tell an edit from none inside one minute (Notion
   * gives a page's time to the minute): formulas and rollups are left out, as they change with no edit.
   */
  static String fingerprint(JsonNode properties) {
    StringBuilder b = new StringBuilder();
    Map<String, JsonNode> sorted = new TreeMap<>();
    properties.properties().forEach(e -> {
      String type = e.getValue().path("type").asString("");
      if (!type.equals("formula") && !type.equals("rollup")) {
        sorted.put(e.getKey(), e.getValue());
      }
    });
    sorted.forEach((k, v) -> b.append(k.length()).append(':').append(k).append('=').append(canonical(v)).append(';'));
    return Digests.shortHash(b.toString());
  }

  private static String canonical(JsonNode n) {
    if (n.isObject()) {
      Map<String, JsonNode> sorted = new TreeMap<>();
      n.properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
      StringBuilder b = new StringBuilder("{");
      sorted.forEach((k, v) -> b.append(k).append(':').append(canonical(v)).append(','));
      return b.append('}').toString();
    }
    if (n.isArray()) {
      StringBuilder b = new StringBuilder("[");
      n.forEach(v -> b.append(canonical(v)).append(','));
      return b.append(']').toString();
    }
    return n.toString();
  }

  // ---------------------------------------------------------------- writing

  /** The type of each property by name, from a database's or a page's {@code properties}. */
  static Map<String, String> types(JsonNode properties) {
    Map<String, String> t = new java.util.LinkedHashMap<>();
    properties.properties().forEach(e -> t.put(e.getKey(), e.getValue().path("type").asString("")));
    return t;
  }

  /** Whether a value is already in Notion's own form: an object with its type's name as a key. */
  static boolean native_(JsonNode v) {
    if (!v.isObject()) {
      return false;
    }
    for (String t : TYPES) {
      if (v.has(t)) {
        return true;
      }
    }
    return false;
  }

  /** Whether every value given is already in Notion's own form (so the property types need not be asked for). */
  static boolean allNative(JsonNode given) {
    for (JsonNode v : given) {
      if (!native_(v)) {
        return false;
      }
    }
    return true;
  }

  /**
   * The properties for a request: a value already in Notion's form goes as it is; a simple value is
   * made into its property's form by the property's type.
   *
   * @param types the type of each property of the database, or null when every value is in Notion's form
   * @param simple whether simple values are allowed (a node set to give Notion's own form still reads them)
   */
  static ObjectNode toNotion(JsonNode given, Map<String, String> types, String where) throws NodeError {
    ObjectNode out = Support.F.objectNode();
    for (Map.Entry<String, JsonNode> e : given.properties()) {
      String name = e.getKey();
      JsonNode v = e.getValue();
      if (native_(v)) {
        out.set(name, v);
        continue;
      }
      String type = types == null ? null : types.get(name);
      if (type == null) {
        throw new NodeError(
            "There is no property named '"
                + Support.cut(name, 60)
                + "' in "
                + where
                + (types == null || types.isEmpty()
                    ? ""
                    : " (its properties: " + String.join(", ", types.keySet().stream().limit(15).map(n -> "'" + Support.cut(n, 40) + "'").toList()) + (types.size() > 15 ? ", ..." : "") + ")")
                + ": names must match exactly, with capitals and spaces");
      }
      if (!WRITABLE.contains(type)) {
        throw new NodeError(
            "The property '" + Support.cut(name, 60) + "' is of the type " + type + ", which Notion computes or does not let a request write");
      }
      out.set(name, one(name, type, v));
    }
    return out;
  }

  private static ObjectNode one(String name, String type, JsonNode v) throws NodeError {
    ObjectNode o = Support.F.objectNode();
    boolean none = v.isNull() || v.isMissingNode();
    switch (type) {
      case "title", "rich_text" -> {
        if (!none && !v.isString() && !v.isNumber() && !v.isBoolean()) {
          throw wrong(name, type, v, "text");
        }
        o.set(type, text(none ? "" : v.asString()));
      }
      case "number" -> {
        if (none || (v.isString() && v.asString().isBlank())) {
          o.putNull("number");
        } else if (v.isNumber()) {
          o.set("number", v);
        } else if (v.isString()) {
          try {
            o.put("number", new java.math.BigDecimal(v.asString().strip()));
          } catch (NumberFormatException e) {
            throw wrong(name, type, v, "a number");
          }
        } else {
          throw wrong(name, type, v, "a number");
        }
      }
      case "checkbox" -> {
        if (v.isBoolean()) {
          o.put("checkbox", v.asBoolean());
        } else if (none) {
          o.put("checkbox", false);
        } else if (v.isString() && (v.asString().equalsIgnoreCase("true") || v.asString().equalsIgnoreCase("false"))) {
          o.put("checkbox", v.asString().equalsIgnoreCase("true"));
        } else {
          throw wrong(name, type, v, "true or false");
        }
      }
      case "select", "status" -> {
        if (none || (v.isString() && v.asString().isEmpty())) {
          if (type.equals("status")) {
            throw new NodeError("The status property '" + Support.cut(name, 60) + "' cannot be cleared: give one of its options");
          }
          o.putNull(type);
        } else if (v.isString()) {
          o.putObject(type).put("name", v.asString());
        } else {
          throw wrong(name, type, v, "the name of an option");
        }
      }
      case "multi_select" -> {
        ArrayNode a = o.putArray("multi_select");
        if (v.isArray()) {
          for (JsonNode n : v) {
            if (!n.isString()) {
              throw wrong(name, type, v, "a list of option names");
            }
            a.addObject().put("name", n.asString());
          }
        } else if (v.isString() && !v.asString().isEmpty()) {
          a.addObject().put("name", v.asString());
        } else if (!none && !v.isString()) {
          throw wrong(name, type, v, "a list of option names");
        }
      }
      case "date" -> {
        if (none || (v.isString() && v.asString().isEmpty())) {
          o.putNull("date");
        } else if (v.isString()) {
          o.putObject("date").put("start", v.asString());
        } else if (v.isObject() && v.path("start").isString()) {
          o.set("date", v);
        } else {
          throw wrong(name, type, v, "a date as text (2026-12-31 or 2026-12-31T09:30:00Z) or {start, end, time_zone}");
        }
      }
      case "url", "email", "phone_number" -> {
        if (none || (v.isString() && v.asString().isEmpty())) {
          o.putNull(type);
        } else if (v.isString()) {
          o.put(type, v.asString());
        } else {
          throw wrong(name, type, v, "text");
        }
      }
      case "relation", "people" -> {
        ArrayNode a = o.putArray(type);
        if (!none && !v.isArray()) {
          throw wrong(name, type, v, "a list of ids");
        }
        for (JsonNode n : v) {
          String id = n.isString() ? n.asString() : n.path("id").asString("");
          ObjectNode item = a.addObject();
          if (type.equals("people")) {
            item.put("object", "user");
          }
          item.put("id", Ids.of(id, type.equals("people") ? "user" : "page"));
        }
      }
      case "files" -> {
        ArrayNode a = o.putArray("files");
        if (!none && !v.isArray()) {
          throw wrong(name, type, v, "a list of addresses or {name, url}");
        }
        int i = 0;
        for (JsonNode n : v) {
          String url = n.isString() ? n.asString() : n.path("url").asString("");
          if (url.isBlank()) {
            throw new NodeError("Item " + i + " of the property '" + Support.cut(name, 60) + "' needs a url");
          }
          String fileName = n.path("name").asString("");
          if (fileName.isBlank()) {
            String path = url.replaceFirst("[?#].*$", "");
            fileName = path.substring(path.lastIndexOf('/') + 1);
            fileName = fileName.isBlank() ? "file" : fileName;
          }
          ObjectNode f = a.addObject();
          f.put("name", fileName);
          f.put("type", "external");
          f.putObject("external").put("url", url);
          i++;
        }
      }
      default -> throw new NodeError("The property '" + name + "' of type " + type + " cannot be written");
    }
    return o;
  }

  private static NodeError wrong(String name, String type, JsonNode v, String wanted) {
    String got = v.isString() ? "text" : v.isNumber() ? "a number" : v.isBoolean() ? "true or false" : v.isArray() ? "a list" : v.isObject() ? "an object" : "nothing";
    return new NodeError("The value for the " + type + " property '" + Support.cut(name, 60) + "' must be " + wanted + ", not " + got);
  }

  /** A text as Notion's rich text: pieces of at most 2,000 characters; none for an empty text. */
  static ArrayNode text(String s) {
    ArrayNode a = Support.F.arrayNode();
    int i = 0;
    while (i < s.length()) {
      int end = Math.min(s.length(), i + TEXT_PIECE);
      if (end < s.length() && Character.isHighSurrogate(s.charAt(end - 1))) {
        end--;
      }
      a.addObject().put("type", "text").putObject("text").put("content", s.substring(i, end));
      i = end;
    }
    return a;
  }

  /** A paragraph block with this text. */
  static ObjectNode paragraph(String s) {
    ObjectNode b = Support.F.objectNode();
    b.put("object", "block");
    b.put("type", "paragraph");
    b.putObject("paragraph").set("rich_text", text(s));
    return b;
  }
}
