#!/usr/bin/env python3
"""Local, model-free synthetic tool worker. No real business action or credentials."""
import json
import os
import urllib.request
import uuid

BASE = os.environ.get("POC_URL", "http://127.0.0.1:8080").rstrip("/")
TOKEN = os.environ["POC_WORKER_TOKEN"]


def post(path, body=None):
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(BASE + path, data=data, method="POST",
        headers={"Authorization": "Bearer " + TOKEN, "Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=10) as response:
        return None if response.status == 204 else json.load(response)


def main():
    lease = post("/v1/worker-leases:acquire")
    if lease is None:
        print("No queued task")
        return
    if lease["capabilityId"] != "cap.validate-artifact" or lease["capabilityVersion"] != "1.0.0":
        raise RuntimeError("Unsupported fixture capability")
    receipt = post("/v1/executions/" + lease["attemptId"] + "/events", {
        "eventId": str(uuid.uuid4()),
        "leaseEpoch": lease["leaseEpoch"],
        "producerSequence": 1,
        "result": "validated:" + lease["inputArtifactRef"],
    })
    print(json.dumps(receipt, ensure_ascii=False))


if __name__ == "__main__":
    main()
