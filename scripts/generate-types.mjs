// Writes places/src/main/kotlin/io/github/opencampingdb/places/Generated.kt, the facts of a place and
// the kind table, from the data repository's schema/place.schema.json and
// schema/kinds.json.
//
//   node scripts/generate-types.mjs <ref>
//
// <ref> is a commit or tag of opencampingdb/data, read from
// raw.githubusercontent.com, so the output names the schema it came from. Run
// it when a new format adds a fact, then commit the file.
//
// Every list of strings becomes an open type, so a value from a later release
// never stops a place from being read.

import { writeFile } from "node:fs/promises";

const ref = process.argv[2];
if (!ref) {
  console.error("usage: node scripts/generate-types.mjs <ref of opencampingdb/data>");
  process.exit(2);
}

async function load(path) {
  const url = `https://raw.githubusercontent.com/opencampingdb/data/${ref}/${path}`;
  const res = await fetch(url);
  if (!res.ok) throw new Error(`${url}: HTTP ${res.status}`);
  return res.json();
}

const schema = await load("schema/place.schema.json");
const kinds = await load("schema/kinds.json");

const RENAMED = { "2wd": "two_wheel_drive", awd: "all_wheel_drive", "4wd": "four_wheel_drive" };
const camel = (name) => (RENAMED[name] ?? name).toLowerCase().replace(/_+([a-z0-9])/g, (_, c) => c.toUpperCase());
const pascal = (name) => camel(name).replace(/^./, (c) => c.toUpperCase());
const constant = (name) => {
  const upper = (RENAMED[name] ?? name).toUpperCase();
  if (!/^[A-Z][A-Z0-9_]*$/.test(upper)) throw new Error(`${name} is not a Kotlin constant: add it to RENAMED`);
  return upper;
};
const KEYWORDS = new Set(["as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if", "in", "interface", "is", "null", "object", "package", "return", "super", "this", "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while"]);
const property = (name) => {
  const out = camel(name);
  if (!/^[a-z][A-Za-z0-9]*$/.test(out) || KEYWORDS.has(out)) throw new Error(`${name} is not a Kotlin name: add it to RENAMED`);
  return out;
};
const quote = (text) => {
  if (/["\\\n$]/.test(text)) throw new Error(`cannot quote ${text}`);
  return `"${text}"`;
};

function kdoc(parts, indent) {
  const text = parts.filter((part) => typeof part === "string" && part !== "");
  if (text.length === 0) return [];
  const lines = text.join("\n\n").replaceAll("*/", "* /").replaceAll("/*", "/ *").split("\n");
  if (lines.length === 1) return [`${indent}/** ${lines[0]} */`];
  return [`${indent}/**`, ...lines.map((line) => `${indent} *${line ? ` ${line}` : ""}`), `${indent} */`];
}

const docOf = (node) => [node.description, typeof node["x-osm"] === "string" ? `OSM: ${node["x-osm"]}` : "", node.deprecated === true ? "Retired: no new values are taken." : ""];

/**
 * A list of known strings that takes any other. A list that mixes true, false
 * and strings, such as fee, reads true as "yes" and false as "no".
 */
function openType(name, values, indent) {
  const inner = `${indent}    `;
  const words = values.map((v) => (v === true ? "yes" : v === false ? "no" : v));
  if (new Set(words).size !== words.length) throw new Error(`${name} has both a flag and its word`);
  const flags = words.some((word, i) => word !== values[i]);
  return [
    ...(flags ? [`${indent}/** \`yes\`, \`no\` or one of the other words the release gives. */`] : []),
    `${indent}@JvmInline`,
    `${indent}public value class ${name}(override val value: String) : OpenValue {`,
    `${inner}override fun toString(): String = value`,
    "",
    `${inner}public companion object {`,
    ...words.map((v) => `${inner}    public val ${constant(v)}: ${name} = ${name}(${quote(v)})`),
    `${inner}}`,
    `${indent}}`,
  ];
}

const OSM_TYPES = new Set(["node", "way", "relation"]);

/** The Kotlin type of a property and how to read it from an `any` value, with any type it needs declared in `nested`. */
function typeOf(name, node, parent, nested, indent) {
  if (Array.isArray(node.enum)) {
    if (node.enum.every((v) => OSM_TYPES.has(v))) return { type: "OsmElementType", read: "text(it)?.let(::OsmElementType)" };
    const typeName = name === "type" ? `${parent}Type` : pascal(name);
    nested.push(openType(typeName, node.enum, indent));
    const reader = node.enum.every((v) => typeof v === "string") ? "text" : "textOrFlag";
    return { type: typeName, read: `${reader}(it)?.let(::${typeName})` };
  }
  switch (node.type) {
    case "string":
      return { type: "String", read: "text(it)" };
    case "integer":
      // An OpenStreetMap id does not fit an Int.
      return name === "id" || name.startsWith("osm_") ? { type: "Long", read: "long(it)" } : { type: "Int", read: "int(it)" };
    case "number":
      return { type: "Double", read: "double(it)" };
    case "boolean":
      return { type: "Boolean", read: "it as? Boolean" };
    case "array": {
      // fuels holds fuel types, entrances holds entrances.
      const item = typeOf(name.replace(/s$/, ""), node.items, parent, nested, indent);
      return { type: `List<${item.type}>`, read: `list(it) { ${item.read} }` };
    }
    case "object": {
      const typeName = pascal(name);
      nested.push(classOf(typeName, node, indent));
      return { type: typeName, read: `record(it, ::${typeName})` };
    }
    default:
      throw new Error(`${parent}.${name}: no Kotlin type for ${JSON.stringify(node).slice(0, 200)}`);
  }
}

function classOf(name, node, indent) {
  const inner = `${indent}    `;
  const required = new Set(node.required ?? []);
  const nested = [];
  const fields = [];
  for (const [key, child] of Object.entries(node.properties)) {
    const { type, read } = typeOf(key, child, name, nested, inner);
    fields.push({ key, name: property(key), type, read, needed: required.has(key), doc: kdoc(docOf(child), inner) });
  }
  return [
    `${indent}public class ${name} internal constructor(json: JSONObject) {`,
    ...fields.flatMap((f) => [...f.doc, `${inner}public val ${f.name}: ${f.type}${f.needed ? "" : "?"} = json.${f.needed ? "needed" : "known"}(${quote(f.key)}) { ${f.read} }`]),
    "",
    `${inner}private val values: List<Any?> get() = listOf(${fields.map((f) => f.name).join(", ")})`,
    "",
    `${inner}override fun equals(other: Any?): Boolean = other is ${name} && values == other.values`,
    `${inner}override fun hashCode(): Int = values.hashCode()`,
    `${inner}override fun toString(): String = describe(${quote(name)}, listOf(${fields.map((f) => quote(f.name)).join(", ")}), values)`,
    ...nested.flatMap((lines) => ["", ...lines]),
    `${indent}}`,
  ];
}

const props = schema.properties;
const osm = props.osm.oneOf.find((n) => n.type === "object");
const rating = props.rating.oneOf.find((n) => n.type === "object");
const sources = Object.values(props.fact_sources.patternProperties)[0].enum;

const out = [
  `// Generated by scripts/generate-types.mjs from opencampingdb/data at ${ref}.`,
  "// Do not edit by hand: run the script again.",
  "",
  "package io.github.opencampingdb.places",
  "",
  "import org.json.JSONObject",
  "",
  "/** The kind of a place, such as `free_camp`. New kinds may arrive in any release: show one you do not know under its group. */",
  ...openType("Kind", kinds.kinds.map((k) => k.code), ""),
  "",
  "/** The family a kind belongs to, such as `overnight` for places to stay. */",
  ...openType("PlaceGroup", kinds.groups, ""),
  "",
  "/** Where a value came from. Treat a source you do not know as not from OpenStreetMap. */",
  ...openType("FactSource", sources, ""),
  "",
  ...kdoc(docOf(props.status), ""),
  ...openType("PlaceStatus", props.status.enum.filter((v) => v !== "merged"), ""),
  "",
  ...kdoc(docOf(props.standing), ""),
  ...openType("PlaceStanding", props.standing.enum, ""),
  "",
  "/** The type of an OpenStreetMap object. */",
  ...openType("OsmElementType", [...OSM_TYPES], ""),
  "",
  "/** Every kind this version of the package knows, with its label and group. */",
  "internal val knownKinds: Map<String, Pair<String, PlaceGroup>> = mapOf(",
  ...kinds.kinds.map((k) => `    ${quote(k.code)} to Pair(${quote(k.label)}, PlaceGroup.${constant(k.group)}),`),
  ")",
  "",
  ...kdoc([osm.description, "The OpenStreetMap object a place comes from."], ""),
  ...classOf("OsmObject", osm, ""),
  "",
  "/** The rating travellers gave a place. */",
  ...classOf("PlaceRating", rating, ""),
  "",
  ...kdoc(docOf(props.label), ""),
  ...classOf("PlaceLabel", props.label, ""),
  "",
  "/** The name of a yes or no fact, to filter by or count. */",
  ...openType("YesNoFact", Object.entries(props.facts.properties).filter(([, node]) => node.type === "boolean").map(([key]) => key), ""),
  "",
  "/** The facts of a place. Every fact is optional: a missing fact means not known, never no and never safe. */",
  ...classOf("Facts", props.facts, ""),
  "",
];

await writeFile(new URL("../places/src/main/kotlin/io/github/opencampingdb/places/Generated.kt", import.meta.url), out.join("\n"));
console.log(`Generated.kt written from ${ref}`);
