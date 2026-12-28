-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

create table __synchronizer_times
(
    synchronizer_id text primary key,
    record_time     timestamptz not null,
    "offset"        bigint      not null
);
comment on table __synchronizer_times is 'Greatest record time seen per synchronizer, and the watermark offset at which it was last raised.';
