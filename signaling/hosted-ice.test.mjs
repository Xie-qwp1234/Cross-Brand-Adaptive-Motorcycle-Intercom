import { createHmac, randomBytes } from "node:crypto";
import { once } from "node:events";
import assert from "node:assert/strict";
import { test } from "node:test";
import { WebSocket } from "ws";
import { hostedIce } from "./hosted-ice.mjs";
import { createRelay } from "./relay.mjs";

test("TURN credentials are time-limited, bound to a connection ID and contain no shared secret", () => {
    const secret = randomBytes(32).toString("hex");
    let now = 1_800_000_000_000;
    const mint = hostedIce(
        {
            STUN_URLS: "stun:voice.example.org:3478",
            TURN_URLS:
                "turn:voice.example.org:3478?transport=udp,turn:voice.example.org:3478?transport=tcp",
            TURN_SHARED_SECRET: secret,
        },
        () => now,
    );
    const first = mint("abc");
    const turn = first.iceServers[1];
    assert.equal(first.expiresAtMs, now + 12 * 60 * 60_000);
    assert.equal(turn.username, `${first.expiresAtMs / 1000}:abc`);
    assert.equal(
        turn.credential,
        createHmac("sha1", secret).update(turn.username).digest("base64"),
    );
    assert.notEqual(turn.credential, mint("other").iceServers[1].credential);
    now += 1000;
    assert.notEqual(turn.credential, mint("abc").iceServers[1].credential);
    assert.ok(!JSON.stringify(first).includes(secret));
    assert.throws(
        () => hostedIce({ TURN_URLS: "turn:voice.example.org" }),
        /TURN_SHARED_SECRET/,
    );
    assert.throws(
        () => hostedIce({ STUN_URLS: "https://voice.example.org" }),
        /Invalid ICE URL/,
    );
});

test(
    "managed clients get ICE configuration from the existing room join",
    { timeout: 5000 },
    async (context) => {
        const relay = createRelay({
            iceFor: hostedIce({ STUN_URLS: "stun:voice.example.org:3478" }),
        }).listen(0, "127.0.0.1");
        await once(relay, "listening");
        const client = new WebSocket(
            `ws://127.0.0.1:${relay.address().port}/signal`,
        );
        context.after(async () => {
            client.terminate();
            await new Promise((resolve, reject) =>
                relay.close((error) => (error ? reject(error) : resolve())),
            );
        });
        await once(client, "open");
        const response = once(client, "message");
        client.send(
            JSON.stringify({
                type: "join",
                profile: "ride",
                room: randomBytes(16).toString("base64url"),
                id: randomBytes(16).toString("base64url"),
            }),
        );
        assert.deepEqual(JSON.parse((await response)[0]), {
            type: "joined",
            iceServers: [{ urls: ["stun:voice.example.org:3478"] }],
        });
    },
);
