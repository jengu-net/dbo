**Status: Adopted.** Reflected in the `calls` verb on the lane's door, the origin's `PlaceCalls` and the place's `CallLine`, described with what every call is checked against in [calls to a place](../arc42-008-crosscutting/processes-and-work/calls-to-a-place.md).

# A place holds a request open for calls

A tenant's origin needs to ask one of its places a short question — a person searching a subject in a system only that
place reaches, a device's state now — and have the answer within about a second, with nothing of the question or the
answer kept. Work cannot carry it: a run is guaranteed, retried, recorded and seconds apart, and keeps what it was
given. And the store holds no connection: everything that crosses between an origin and its places is pulled by the
place over plain HTTP, and the store never opens a connection outwards.

**Direction: the place holds one plain HTTP request open to its origin. The origin answers it with a call when one
arrives; the place sends the call's answer, and with it opens the next request. The connection is the place's, opened
as its lane is, and carried outside core.**

## The place asks, the origin answers with a call

A place already reaches its origin and is never reached: it sits behind networks that accept nothing inward, and the
lane assumes so. A call reverses who asks, not who connects. The place sends a request naming the kinds it answers;
the origin holds it until a call for the place arrives, or until a quiet interval passes and it answers *nothing*; the
place sends the answer to that call and, in the same exchange, is held again. An origin with a call and no request
held tells its asker the place is not connected, at once rather than after the time a call may take.

## Why not a WebSocket

A WebSocket is quicker per call and carries both ways on one connection. It was not chosen because:

- **The store's server is the JDK's `HttpServer`, which speaks no WebSocket.** A WebSocket door would live only in an
  assembly with a servlet container, as the sample carriers do, and the store's own doors would answer one way and its
  calls another.
- **A place's network passes plain HTTP.** The proxies in front of places pass a held request as they pass the lane; a
  connection upgraded to a WebSocket is what such proxies most often break, and the place cannot tell why.
- **One round trip more per call is within the time a call may take.** A call waits five seconds; the extra exchange is
  milliseconds.

A WebSocket carrier can come later behind the same SPI, chosen per deployment, without the origin or the place
changing how a call is asked or checked.

## A connection of its own

The calls' request is not the lane's. The lane catches up in sweeps that can run long, and a call must never wait
behind one; either may fail without the other. The request authenticates as the lane does, with the place's lane
credential, so the origin knows which place holds it.

## Consequences

- **The store now holds a request open.** That changes the stance its sync code states. The connection stays the
  place's to open and the carrier stays outside core, behind an SPI, as every network transport does.
- **An origin keeps, per place, at most the requests held and the calls waiting on them**, in memory: nothing of a call
  outlives its answer, and a restart drops what was waiting, its askers told the place did not answer.
- **What a call is checked against at the place**, who may ask and the audit entry it leaves are the item's to build,
  not this record's to decide.
