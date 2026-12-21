#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Generate one SeaTunnel job per label to export a graph, or to restore it.

Export writes ``schema.json`` plus ``vertices/<label>`` and ``edges/<label>``
below a backup directory. Restore reads that layout into an empty graph that
already has the same Schema, and can take the Schema from the backup instead of
the live source graph.
"""
import argparse
import base64
import json
import os
import urllib.request

TYPE_MAP = {
    # The Sink compares declared SeaTunnel types with the existing Schema, and a
    # HugeGraph DATE property must be declared as TIMESTAMP; STRING is rejected.
    'TEXT': 'string', 'BLOB': 'string', 'DATE': 'timestamp', 'UUID': 'string',
    'BOOLEAN': 'boolean', 'BYTE': 'int', 'INT': 'int', 'LONG': 'long',
    'FLOAT': 'float', 'DOUBLE': 'double',
}

VERTEX_COLUMNS = ['"~id"', '"~label"']
EDGE_COLUMNS = ['"~id"', '"~label"', '"~source_id"', '"~source_label"',
                '"~target_id"', '"~target_label"']


def fetch_schema(url):
    user = os.environ.get('HG_SOURCE_USERNAME') or os.environ.get('HG_USERNAME', 'admin')
    password = os.environ.get('HG_SOURCE_PASSWORD') or os.environ['HG_PASSWORD']
    token = base64.b64encode((user + ':' + password).encode()).decode()
    request = urllib.request.Request(url.rstrip('/') + '/schema',
                                     headers={'Authorization': 'Basic ' + token})
    with urllib.request.urlopen(request, timeout=60) as response:
        return json.load(response)


def field_lines(options, names):
    keys = {option['name']: option for option in options['propertykeys']}
    lines = []
    for name in names:
        if name.startswith('"~'):
            # Reserved "~" columns are always single-valued strings.
            lines.append('      %s = string' % name)
            continue
        option = keys[name]
        if option['data_type'] not in TYPE_MAP:
            raise SystemExit(
                'Unsupported property type %r for %r; extend TYPE_MAP before '
                'backing up this graph' % (option['data_type'], name))
        data_type = TYPE_MAP[option['data_type']]
        if option.get('cardinality', 'SINGLE') != 'SINGLE':
            data_type = 'array<%s>' % data_type
        lines.append('      "%s" = %s' % (name, data_type))
    return lines


def split_graph_url(url):
    """Return (graph space, graph name) from a graph URL."""
    parts = [part for part in url.rstrip('/').split('/') if part]
    if len(parts) < 4 or parts[-2] != 'graphs':
        raise SystemExit(
            'The graph URL must end with /graphspaces/<space>/graphs/<name>: ' + url)
    return parts[-3], parts[-1]


def export_config(space, graph, label, kind, path):
    return '''env { job.mode = BATCH, parallelism = 1 }
source {
  HugeGraph {
    host = ${HG_HOST}
    port = ${HG_PORT}
    protocol = ${HG_PROTOCOL}
    graph_space = "%s"
    graph_name = "%s"
    username = ${HG_USERNAME}
    password = ${HG_PASSWORD}
    label = "%s"
    label_type = %s
    page_size = 1000
    time_zone = UTC
  }
}
sink {
  LocalFile {
    path = "%s/%s"
    file_format_type = "json"
    single_file_mode = true
    have_partition = false
  }
}
''' % (space, graph, label, kind, path, label)


def restore_config(kind, element, options, source_path, space, target_graph):
    is_edge = kind == 'EDGE'
    props = element['properties']
    columns = (EDGE_COLUMNS if is_edge else VERTEX_COLUMNS) + props

    if is_edge:
        extra = ''
        if element['frequency'] == 'MULTIPLE':
            keys = ', '.join('"%s"' % key for key in element.get('sort_keys', []))
            extra = '        sortKeys = [%s]\n' % keys
        prop_line = '' if not element['properties'] else \
            '        properties = [%s]\n' % ', '.join(
                '"%s"' % prop for prop in element['properties'])
        mapping = '''      {
        type = EDGE
        label = "%s"
        timeZone = UTC
        frequency = %s
%s        sourceConfig { label = "%s", idFields = ["~source_id"] }
        targetConfig { label = "%s", idFields = ["~target_id"] }
%s      }''' % (element['name'], element['frequency'], extra,
              element['source_label'], element['target_label'], prop_line)
    else:
        keys = element.get('primary_keys') or ['~id']
        id_fields = ', '.join('"%s"' % key for key in keys)
        prop_line = '' if not element['properties'] else \
            '        properties = [%s]\n' % ', '.join(
                '"%s"' % prop for prop in element['properties'])
        mapping = '''      {
        type = VERTEX
        label = "%s"
        timeZone = UTC
        idStrategy = %s
        idFields = [%s]
%s      }''' % (element['name'], element['id_strategy'], id_fields, prop_line)

    return '''env { job.mode = BATCH, parallelism = 1 }
source {
  LocalFile {
    path = "%s"
    file_format_type = "json"
    schema { fields {
%s
    } }
  }
}
sink {
  HugeGraph {
    host = ${HG_TARGET_HOST}
    port = ${HG_TARGET_PORT}
    protocol = ${HG_TARGET_PROTOCOL}
    graph_space = "%s"
    graph_name = "%s"
    username = ${HG_TARGET_USERNAME}
    password = ${HG_TARGET_PASSWORD}
    schema_save_mode = ERROR_WHEN_SCHEMA_NOT_EXIST
    check_vertex = true
    batch_size = 200
    mappings = [
%s
    ]
  }
}
''' % (source_path, '\n'.join(field_lines(options, columns)),
       space, target_graph, mapping)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest='command', required=True)

    export = commands.add_parser('export', help='Write one job per label')
    export.add_argument('--graph-url', required=True,
                        help='Graph URL, including graph space and name')
    export.add_argument('--backup-dir', required=True,
                        help='Backup directory inside the engine Pod')
    export.add_argument('--out', default='out', help='Where to write job files')

    restore = commands.add_parser('restore', help='Write one job per label')
    restore.add_argument('--graph-url',
                         help='Source graph URL used to read Schema; omit with --schema-file')
    restore.add_argument('--schema-file',
                         help='schema.json written by export; used instead of --graph-url')
    restore.add_argument('--backup-dir', required=True,
                         help='Backup directory inside the engine Pod')
    restore.add_argument('--target-graph', required=True,
                         help='Existing, empty target graph name')
    restore.add_argument('--target-space', default='DEFAULT',
                         help='Graph space of the target graph')
    restore.add_argument('--out', default='out', help='Where to write job files')

    args = parser.parse_args()

    if args.command == 'restore':
        if not args.graph_url and not getattr(args, 'schema_file', None):
            parser.error('restore needs --graph-url or --schema-file')
        if getattr(args, 'schema_file', None):
            with open(args.schema_file) as handle:
                schema = json.load(handle)
            space, graph = args.target_space, args.target_graph
        else:
            schema = fetch_schema(args.graph_url)
            space, graph = split_graph_url(args.graph_url)
    else:
        schema = fetch_schema(args.graph_url)
        space, graph = split_graph_url(args.graph_url)

    os.makedirs(args.out, exist_ok=True)
    written = 0

    for kind, key, folder in (('VERTEX', 'vertexlabels', 'vertices'),
                              ('EDGE', 'edgelabels', 'edges')):
        for element in schema[key]:
            name = element['name']
            if args.command == 'export':
                body = export_config(space, graph, name, kind,
                                     args.backup_dir.rstrip('/') + '/' + folder)
            else:
                body = restore_config(kind, element, schema,
                                      '%s/%s/%s' % (args.backup_dir.rstrip('/'),
                                                    folder, name),
                                      args.target_space, args.target_graph)
            path = os.path.join(args.out, '%s_%s.conf' % (folder, name))
            with open(path, 'w') as handle:
                handle.write(body)
            written += 1

    if args.command == 'export':
        path = os.path.join(args.out, 'schema.json')
        with open(path, 'w') as handle:
            json.dump(schema, handle, ensure_ascii=False, indent=2)
            handle.write('\n')

    automatic = [label['name'] for label in schema['vertexlabels']
                 if label.get('id_strategy') == 'AUTOMATIC']
    print(json.dumps({'jobs': written, 'out': args.out,
                      'automatic_id_labels': automatic,
                      'labels': {key: len(schema[key])
                                 for key in ('vertexlabels', 'edgelabels')}}))


if __name__ == '__main__':
    main()
