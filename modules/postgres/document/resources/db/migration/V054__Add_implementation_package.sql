-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

alter table __contracts add column implementation_package_pk bigint;

alter type contract
    add attribute implementation_package_name text,
    add attribute implementation_package_version text,
    add attribute implementation_package_id text;

alter type activation
    add attribute implementation_package_name text,
    add attribute implementation_package_version text,
    add attribute implementation_package_id text;

alter type deactivation
    add attribute implementation_package_name text,
    add attribute implementation_package_version text,
    add attribute implementation_package_id text;
