#!/usr/bin/env python3
"""Decompose one goal into bounded parallel scopes, then combine and verify their commits."""
import argparse
import json
import uuid
import urllib.request


def build_workflow(goal, parts, repo, base, timeout=1800, prefix=None):
    if len(parts) < 2:
        raise ValueError('Provide at least two independent scopes')
    prefix = prefix or uuid.uuid4().hex
    tasks = []
    publications = []
    for index, part in enumerate(parts):
        name = 'part-%d' % (index + 1)
        publication = prefix + '-' + name
        publications.append(publication)
        spec = dict(repo=repo, base=base, publish=publication, mode='code',
                    prompt='Overall goal:\n' + goal + '\nYour independent scope:\n' + part
                    + '\nOther workers handle the other scopes. Avoid editing their files.')
        tasks.append(dict(key=name, command='forge-codex', arguments=[json.dumps(spec)],
                          timeoutSeconds=timeout, maxAttempts=1, dependsOn=[]))
    spec = dict(repo=repo, base=base, publish=prefix + '-combined', mode='integrate',
                inputs=publications, prompt='Overall goal:\n' + goal
                + '\nThe independent commits have been combined. Verify the full goal, '
                'run integration tests, and fix any integration gaps. Do not push.')
    tasks.append(dict(key='combine', command='forge-codex', arguments=[json.dumps(spec)],
                      timeoutSeconds=timeout, maxAttempts=1,
                      dependsOn=[task['key'] for task in tasks]))
    return dict(name='Codex: ' + goal[:100], tasks=tasks)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--goal', required=True)
    parser.add_argument('--part', action='append', required=True,
                        help='Independent scope with explicit file boundaries; repeat at least twice')
    parser.add_argument('--repo', required=True, help='Worker-local repository alias')
    parser.add_argument('--base', required=True, help='Full shared base commit SHA')
    parser.add_argument('--controller', default='http://localhost:8080')
    parser.add_argument('--timeout', type=int, default=1800)
    parser.add_argument('--submit', action='store_true', help='Submit instead of printing reviewable JSON')
    args = parser.parse_args()
    workflow = build_workflow(args.goal, args.part, args.repo, args.base, args.timeout)
    if not args.submit:
        print(json.dumps(workflow, indent=2))
        return
    request = urllib.request.Request(args.controller.rstrip('/') + '/api/workflows',
                                     data=json.dumps(workflow).encode(),
                                     headers={'Content-Type': 'application/json'}, method='POST')
    with urllib.request.urlopen(request, timeout=30) as response:
        print(json.dumps(json.load(response), indent=2))


if __name__ == '__main__':
    main()
