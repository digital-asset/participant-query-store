-- Copyright (c) 2026 Digital Asset (Switzerland) GmbH and/or its affiliates. All rights reserved.
-- SPDX-License-Identifier: Apache-2.0

create or replace function __contract_tpe4name(qname text) returns __contract_tpe.pk%type as
$$
declare
    result bigint;
begin
    case (select count(*) from __contract_tpe where array [qname] <@ aliases)
    when 0 then
        raise exception 'Identifier not found: %' , qname;
    when 1 then
        select pk from __contract_tpe where array [qname] <@ aliases into result;
    else
        raise exception 'Ambiguous identifier: %' , qname;
    end case;
    return result;
end
$$ language plpgsql immutable -- immutable because __contract_tpe rarely changes.
                    parallel safe
                    strict;

create or replace function __exercise_tpe4name(qname text) returns __exercise_tpe.pk%type as
$$
declare
    result bigint;
begin
    case (select count(*) from __exercise_tpe where array [qname] <@ aliases)
    when 0 then
        raise exception 'Identifier not found: %' , qname;
    when 1 then
        select pk from __exercise_tpe where array [qname] <@ aliases into result;
    else
        raise exception 'Ambiguous identifier: %' , qname;
    end case;
    return result;
end
$$ language plpgsql immutable
                    parallel safe
                    strict;

create or replace function __contract_tpe_from_exercise_name(qname text) returns __contract_tpe.pk%type as
$$
select __contract_tpe4name(template_fqn)
from __exercise_tpe
where pk = __exercise_tpe4name(qname);
$$ language sql immutable
                parallel safe
                strict;

create or replace function __nearest_ix_floor("offset" checkpoint."offset"%type) returns checkpoint.ix%type as
$$
declare
    result bigint;
begin
    if "offset" > latest_offset() then
        raise exception 'Offset % is after the latest known offset %' , "offset", latest_offset();
    end if;
    if "offset" < oldest_offset() then
        raise exception 'Offset % is before the oldest known offset %' , "offset", oldest_offset();
    end if;
    select ix into result from __transactions t
    where t."offset" <= __nearest_ix_floor."offset" order by t."offset" desc limit 1;
    return result;
end
$$ language plpgsql immutable parallel safe;

create or replace function __nearest_ix_ceil("offset" checkpoint."offset"%type) returns checkpoint.ix%type as
$$
declare
    result bigint;
begin
    if "offset" > latest_offset() then
        raise exception 'Offset % is after the latest known offset %' , "offset", latest_offset();
    end if;
    if "offset" < oldest_offset() then
        raise exception 'Offset % is before the oldest known offset %' , "offset", oldest_offset();
    end if;
    select ix into result from __transactions t
    where t."offset" >= __nearest_ix_ceil."offset" order by t."offset" asc limit 1;
    return result;
end
$$ language plpgsql immutable parallel safe;

create or replace function __nearest_unpruned_ix_ceil("offset" checkpoint."offset"%type) returns checkpoint.ix%type as
$$
begin
    if "offset" < pruned_offset() then
        raise exception 'Offset % is before the pruned offset %', "offset", pruned_offset();
    end if;
    return __nearest_ix_ceil("offset");
end
$$ language plpgsql stable parallel safe;

create or replace function __contracts(qname text default null) returns setof contract
as
$$
select tpe.template_fqn,
       tpe.payload_type,
       case when c.activation_type = 'create' then c.activate_event_pk end as create_event_pk,
       case when c.activation_type = 'create' then ae.event_id end as create_event_id,
       case when c.activation_type = 'create' then c.activated_at_ix end as created_at_ix,
       case when c.activation_type = 'create' then at."offset" end as created_at_offset,
       case when (c.deactivation_type is null or c.deactivation_type = 'archive') then c.deactivate_event_pk end as archive_event_pk,
       case when (c.deactivation_type is null or c.deactivation_type = 'archive') then de.event_id end as archive_event_id,
       case when (c.deactivation_type is null or c.deactivation_type = 'archive') then c.deactivated_at_ix end as archived_at_ix,
       case when (c.deactivation_type is null or c.deactivation_type = 'archive') then dt."offset" end as archived_at_offset,
       c.life_ix,
       c.contract_id,
       c.payload,
       c.contract_key,
       c.metadata,
       coalesce(c.created_effective_at, at.effective_at) as created_effective_at,
       dt.effective_at as archived_effective_at, -- safe because reassignment updates don't have an effective_at
       c.redaction_id,
       p.name,
       p.version,
       p.id,
       c.signatories,
       c.observers,
       -- Backward compatibility: __events.witnesses was added in 3.8, __contracts.witnesses is not populated after 3.8
       COALESCE(ae.witnesses, c.witnesses),
       c.divulged_only,
       -- Storage optimization and backward compatibility:
       -- We don't store the creation package id on the contract if it is the same as the representative package,
       -- which is the common case.
       -- It was also not stored before the creation_package_id column was added. In those cases, the package id
       -- was always the creation package id.
       COALESCE(c.creation_package_id, p.id) as creation_package_id,
       c.contract_key_hash,
       c.activate_event_pk,
       ae.event_id,
       c.activated_at_ix,
       at."offset",
       c.activated_at_record_time,
       c.activation_type,
       c.deactivate_event_pk,
       de.event_id,
       c.deactivated_at_ix,
       dt."offset",
       dt.record_time,
       c.deactivation_type,
       c.synchronizer_id,
       c.tpe_pk,
       ip.name,
       ip.version,
       ip.id
from __contracts c
    left join __contract_tpe tpe on tpe.pk = c.tpe_pk
    left join __transactions at on at.ix = c.activated_at_ix
    left join __transactions dt on dt.ix = c.deactivated_at_ix
    left join __events ae on ae.pk = c.activate_event_pk
    left join __events de on de.pk = c.deactivate_event_pk
    left join __packages p on c.package_pk = p.pk
    left join __packages ip on ip.pk = c.implementation_package_pk
where qname is null or c.tpe_pk = __contract_tpe4name(qname)
$$ language sql stable
                parallel safe;


create or replace function __exercises(qname text default null) returns setof exercise
as
$$
select tpe.template_fqn,
       tpe.choice_fqn,
       tpe.choice,
       tpe.consuming,
       e.exercise_event_pk,
       ee.event_id,
       e.exercised_at_ix,
       t."offset",
       e.contract_id,
       e.argument,
       e.result,
       t.effective_at,
       e.redaction_id,
       p.name,
       p.version,
       p.id,
       c.signatories,
       c.observers,
       e.controllers,
       e.last_descendant_node_id,
       -- Backward compatibility: __events.witnesses was added in 3.8, __exercises.witnesses is not populated after 3.8
       COALESCE(ee.witnesses, e.witnesses),
       t.record_time,
       e.synchronizer_id
from __exercises e
         left join __contracts c on c.contract_id = e.contract_id and c.tpe_pk = e.contract_tpe_pk
             and c.activated_at_ix <= e.exercised_at_ix
             and (c.deactivated_at_ix is null or e.exercised_at_ix <= c.deactivated_at_ix)
             and (c.synchronizer_id is null or c.synchronizer_id = e.synchronizer_id)
         left join __exercise_tpe tpe on tpe.pk = e.tpe_pk
         left join __transactions t on t.ix = e.exercised_at_ix
         left join __events ee on ee.pk = e.exercise_event_pk
         left join __packages p on e.package_pk = p.pk
where qname is null
   or (e.tpe_pk = __exercise_tpe4name(qname) and e.contract_tpe_pk = __contract_tpe_from_exercise_name(qname))
$$ language sql stable
                parallel safe;

create or replace procedure __initialize_contract_implements(template_fqn text, interface_fqn text) as
$$
declare
    pk_template    bigint;
    pk_interface   bigint;
    already_exists boolean;
begin
    select pk
    from __contract_tpe t
    where t.template_fqn = __initialize_contract_implements.template_fqn
    into pk_template;
    select pk
    from __contract_tpe t
    where t.template_fqn = __initialize_contract_implements.interface_fqn
    into pk_interface;
    select exists (select 1
                   from __contract_implements t
                   where t.template_pk = pk_template
                     and t.interface_pk = pk_interface)
    into already_exists;
    if already_exists = false then
        insert into __contract_implements (template_pk, interface_pk) values (pk_template, pk_interface);
    end if;
end;
$$ language plpgsql;


create or replace procedure __initialize_contract_tpe(
    package_name text,
    module_name text,
    entity_name text,
    payload_type __payload_type
) as
$$
declare
    new_tpe_pk bigint;
begin
    select pk
    from __contract_tpe tpe
    where tpe.template_fqn =
          __initialize_contract_tpe.package_name
              || ':' || __initialize_contract_tpe.module_name
              || ':' || __initialize_contract_tpe.entity_name
    into new_tpe_pk;

    if new_tpe_pk is null then
        insert into __contract_tpe(package_name, module_name, entity_name, payload_type, aliases)
        values (package_name, module_name, entity_name, payload_type,
                __make_aliases(package_name, module_name, entity_name))
        returning pk into new_tpe_pk;

        execute format(
                'create table %I partition of __contracts for values in(%L)',
                '__contracts_' || new_tpe_pk,
                new_tpe_pk
                );
        execute format(
                'alter table %I alter column metadata set storage external',
                '__contracts_' || new_tpe_pk
                );
        execute format(
                'create table %I partition of __reassignments for values in(%L)',
                '__reassignments_' || new_tpe_pk,
                new_tpe_pk
                );
    end if;
end;
$$ language plpgsql;


create or replace procedure __initialize_exercise_tpe(
    package_name text,
    module_name text,
    entity_name text,
    choice text,
    consuming bool
) as
$$
declare
    new_tpe_pk bigint;
begin
    select pk
    from __exercise_tpe tpe
    where tpe.choice_fqn =
          __initialize_exercise_tpe.package_name
              || ':' || __initialize_exercise_tpe.module_name
              || ':' || __initialize_exercise_tpe.entity_name
              || ':' || __initialize_exercise_tpe.choice
    into new_tpe_pk;

    if new_tpe_pk is null then
        insert into __exercise_tpe(package_name, module_name, entity_name, choice, consuming, aliases)
        values (package_name, module_name, entity_name, choice, consuming,
                __make_aliases(package_name, module_name, entity_name, choice))
        returning pk into new_tpe_pk;

        execute format(
                'create table %I partition of __exercises for values in(%L)',
                '__exercises_' || new_tpe_pk,
                new_tpe_pk
                );
    end if;
end;
$$ language plpgsql;


create or replace procedure __initialize_package(package_name text, package_version text, package_id text) as
$$
declare
    pkg bigint;
begin
    select pk
    from __packages pkgs
    where pkgs.name = package_name
      and pkgs.version = package_version
      and pkgs.id = package_id
    into pkg;
    if pkg is null then
        insert into __packages(name, version, id) values (package_name, package_version, package_id);
    end if;
end;
$$ language plpgsql;


create or replace function __make_aliases(package_name text, module_name text, entity_name text) returns text[] as
$$
declare
    q_name  text;
    fq_name text;
begin
    q_name := module_name || ':' || entity_name;
    fq_name := package_name || ':' || q_name;
    return array [fq_name, q_name, entity_name];
end;
$$ language plpgsql immutable
                    parallel safe
                    strict;

create or replace function __make_aliases(
    package_name text,
    module_name text,
    entity_name text,
    choice_name text
) returns text[] as
$$
begin
    return array [
        package_name || ':' || module_name || ':' || entity_name || ':' || choice_name,
        module_name || ':' || entity_name || ':' || choice_name,
        entity_name || ':' || choice_name,
        choice_name
        ];
end;
$$ language plpgsql immutable
                    parallel safe
                    strict;


create or replace function oldest_checkpoint() returns setof checkpoint as
$$
    select "offset", ix from __transactions order by "offset" limit 1;
$$ language sql rows 1 stable parallel safe;
comment on function oldest_checkpoint is 'Returns the oldest (earliest) checkpoint in the history.';

create or replace function latest_checkpoint() returns setof checkpoint as
$$
    select "offset", ix from __watermark where "offset" is not null and ix is not null;
$$ language sql rows 1 stable parallel safe;
comment on function latest_checkpoint() is 'Returns the latest (newest) checkpoint in the history. Its offset can be above the newest transaction: the ledger reports progress without one.';

create or replace function validate_offset_exists("offset" checkpoint."offset"%type) returns checkpoint."offset"%type as
$$
declare
    first_offset  bigint;
    latest_offset bigint;
begin
    -- Retrieve latest and first checkpoints
    first_offset  := (select c."offset" from oldest_checkpoint() c);
    latest_offset := (select c."offset" from latest_checkpoint() c);

    if "offset" < first_offset then
        raise exception 'Illegal offset % is outside lower bounds of contiguous history', "offset";
    end if;
    if "offset" > latest_offset then
        raise exception 'Illegal offset % is beyond upper bounds of contiguous history', "offset";
    end if;
    return "offset";
end;
$$ language plpgsql stable strict;
comment on function validate_offset_exists(checkpoint."offset"%type) is 'Validate that the offset in question is part of ingested contiguous history.';

create or replace function set_oldest("offset" checkpoint."offset"%type) returns checkpoint."offset"%type as
$$
select set_config('pqs.session_offset_oldest', validate_offset_exists("offset")::text, false);
select "offset";
$$ language sql stable;
comment on function set_oldest(checkpoint."offset"%type) is $$Sets 'session_offset_oldest' to the given offset, or clears it if null.$$;

create or replace function set_latest("offset" checkpoint."offset"%type) returns checkpoint."offset"%type as
$$
select set_config('pqs.session_offset_latest', validate_offset_exists("offset")::text, false);
select "offset";
$$ language sql stable;
comment on function set_latest(checkpoint."offset"%type) is $$Sets 'session_offset_latest' to the given offset, or clears it if null.$$;

create or replace function latest_offset() returns checkpoint."offset"%type as
$$
select case
           when coalesce(current_setting('pqs.session_offset_latest', true), '') = ''
               then (select "offset" from latest_checkpoint())
           else current_setting('pqs.session_offset_latest', false)::bigint
           end;
$$ language sql stable
                parallel safe;
comment on function latest_offset is 'Returns the latest (newest) offset in the history. It need not be the offset of a transaction.';

create or replace function oldest_offset() returns checkpoint."offset"%type as
$$
select case
           when coalesce(current_setting('pqs.session_offset_oldest', true), '') = ''
               then (select "offset" from oldest_checkpoint())
           else current_setting('pqs.session_offset_oldest', false)::bigint
           end;
$$ language sql stable
                parallel safe;
comment on function oldest_offset is 'Returns the oldest (earliest) offset in the history.';

create or replace function pruned_offset() returns checkpoint."offset"%type as
$$
    select pruned_offset from __pruning_metadata;
$$ language sql stable parallel safe;
comment on function pruned_offset is 'Returns the offset of the last pruning operation, or NULL if never pruned.';


create or replace function nearest_offset(cutoff_ts timestamptz) returns checkpoint."offset"%type as $$
declare
    result bigint;
begin
    raise info 'Finding closest offset prior to cut-off timestamp: % (UTC)', cutoff_ts;
    select max(tx."offset") into result from __transactions tx, __watermark wm where tx.effective_at <= cutoff_ts and tx."offset" <= wm."offset";
    raise info 'Determined closest offset: %', result;
    return result;
end;
$$ language plpgsql stable strict;
comment on function nearest_offset(timestamptz) is
        'Returns the closest offset prior to the given cut-off timestamp.';

create or replace function nearest_offset(cutoff interval) returns bigint as $$
begin
    raise info 'Current time: % (UTC)', now();
    raise info 'Finding closest offset prior to cut-off interval ago: %', cutoff;
    return nearest_offset(now() - cutoff);
end;
$$ language plpgsql stable strict;
comment on function nearest_offset(interval) is 'Returns the closest offset prior to the given cut-off interval ago.';


create or replace function validate_pruning_offset(min_offset checkpoint."offset"%type)
    returns table
            (
                squash_inclusive      bigint,
                new_oldest            bigint,
                affected_transactions integer
            )
as $$
declare
    first_offset  bigint;
    latest_offset bigint;
    last_pruned   bigint;
begin
    -- Retrieve latest and first checkpoints
    first_offset := (select "offset" from oldest_checkpoint());
    latest_offset := (select "offset" from latest_checkpoint());
    squash_inclusive := (select min("offset") from __transactions where "offset" >= min_offset);
    new_oldest := (select min("offset") from __transactions where "offset" > squash_inclusive and "offset" <= latest_offset);
    last_pruned := (select pruned_offset from __pruning_metadata);

    -- Legacy prune_to_offset persists the first surviving offset as pruned_offset,
    -- so only strictly earlier offsets are already pruned: treat as no-op
    if last_pruned is not null and min_offset < last_pruned then
        raise warning 'Already pruned past offset %, nothing to do.', last_pruned;
        return;
    end if;

    if min_offset < first_offset then
        raise exception 'Illegal pruning offset % is outside lower bounds of contiguous history', min_offset;
    end if;
    -- No transaction above the pruning offset within the watermark: nothing would be left as the oldest
    if min_offset <= latest_offset and new_oldest is null then
        raise exception 'Illegal pruning offset % coincides with latest consistent checkpoint of contiguous history', min_offset;
    end if;
    if min_offset > latest_offset then
        raise exception 'Illegal pruning offset % is beyond upper bounds of contiguous history', min_offset;
    end if;

    -- Defensively ensure that there is a new_oldest - this error should never be raised
    if new_oldest is null then
        raise exception 'No offset found after offset %, aborting pruning operation', squash_inclusive;
    end if;

    affected_transactions := (select count(*) from __transactions where "offset" <= squash_inclusive);

    return query select squash_inclusive, new_oldest, affected_transactions;
end;
$$ language plpgsql strict;
comment on function validate_pruning_offset(checkpoint."offset"%type)
    is $$This function validates the offset for pruning and returns the minimum offset for pruning,
the new genesis offset, and the expected number of transactions to be affected by the pruning operation.$$;

create or replace procedure __lock_maintenance(caller text) as
$$
begin
    -- 5263699 must match DocumentPostgres.MaintenanceLockKey
    if not pg_try_advisory_xact_lock(
            5263699,
            -- the schema this call's tables resolve to; current_schema() can differ, e.g. with search_path = 'other, public'
            (select relnamespace::int from pg_class where oid = '__watermark'::regclass)) then
        raise exception 'Cannot run % because a prune, reset or schema migration is in progress', caller
            using errcode = 'lock_not_available';
    end if;
end;
$$ language plpgsql;

create or replace function __validate_max_pruned_offset(max_pruned_offset checkpoint."offset"%type)
    returns table
            (
                pruning_boundary_offset bigint
            )
as $$
declare
    first_offset  bigint;
    latest_offset bigint;
    last_pruned   bigint;
begin
    -- Retrieve latest and first checkpoints
    first_offset := (select "offset" from oldest_checkpoint());
    latest_offset := (select "offset" from latest_checkpoint());
    pruning_boundary_offset := (select min("offset") from __transactions where "offset" > max_pruned_offset and "offset" <= latest_offset);
    last_pruned := (select pruned_offset from __pruning_metadata);

    -- Already pruned past this offset: treat as no-op (return empty set)
    if last_pruned is not null and max_pruned_offset <= last_pruned then
        raise warning 'Already pruned past offset %, nothing to do.', last_pruned;
        return;
    end if;

    if max_pruned_offset < first_offset then
        raise exception 'Illegal pruning offset % is outside lower bounds of contiguous history', max_pruned_offset;
    end if;
    -- No transaction above the pruning offset within the watermark: nothing would be left as the oldest
    if max_pruned_offset <= latest_offset and pruning_boundary_offset is null then
        raise exception 'Illegal pruning offset % coincides with latest consistent checkpoint of contiguous history', max_pruned_offset;
    end if;
    if max_pruned_offset > latest_offset then
        raise exception 'Illegal pruning offset % is beyond upper bounds of contiguous history', max_pruned_offset;
    end if;

    -- Defensively ensure that there is a pruning_boundary_offset - this error should never be raised
    if pruning_boundary_offset is null then
        raise exception 'No offset found after offset %, aborting pruning operation', max_pruned_offset;
    end if;

    return query select pruning_boundary_offset;
end;
$$ language plpgsql strict;
comment on function __validate_max_pruned_offset(checkpoint."offset"%type) is
$$This function validates the offset for pruning and returns the pruning boundary.
The pruning boundary is the first offset that will not be pruned.$$;

create or replace function prune_archived_to_offset(max_pruned_offset checkpoint."offset"%type)
    returns table
            (
                pruning_boundary_offset bigint,
                deleted_contracts integer,
                deleted_exercises integer,
                deleted_events integer,
                deleted_transactions integer,
                deleted_reassignments integer
            )
as $$
declare
    cutoff_ix checkpoint.ix%type;
    new_oldest bigint;
begin
    call __lock_maintenance('prune_archived_to_offset');

    -- Log the offset
    raise log 'Pruning up to and including offset: %', max_pruned_offset;

    -- Validate the provided offset (returns empty set if already pruned)
    select validation.pruning_boundary_offset into pruning_boundary_offset
    from __validate_max_pruned_offset(max_pruned_offset) as validation;

    -- Already pruned: return zeroed stats
    if pruning_boundary_offset is null then
        return query select null::bigint, 0, 0, 0, 0, 0;
        return;
    end if;

    select ix into cutoff_ix from __transactions where "offset" = pruning_boundary_offset;

    with deleted_contracts as (
        delete from __contracts c
        where
            -- prune contracts that were deactivated prior to cutoff
            c.deactivated_at_ix < cutoff_ix
            -- prune divulged-only contracts that existed prior to cutoff
            or (c.divulged_only and c.activated_at_ix < cutoff_ix)
        returning c.activate_event_pk, c.deactivate_event_pk, c.activation_type, c.deactivation_type
    ),
    -- prune exercises that happened prior to cutoff
    deleted_exercises as (
        delete from __exercises where exercised_at_ix < cutoff_ix
        returning exercise_event_pk
    ),
    -- prune create, archive and exercise events
    deleted_events as (
        delete from __events e
        using (
            select activate_event_pk as pk from deleted_contracts
            union all
            select deactivate_event_pk from deleted_contracts where deactivate_event_pk is not null
            union all
            select exercise_event_pk from deleted_exercises
        ) d
        where e.pk = d.pk and e.tx_ix < cutoff_ix
        returning 1
    ),
    -- prune the reassignment log of the pruned contracts, in step with their events
    deleted_reassignments as (
        delete from __reassignments r
        using (
            select activate_event_pk as pk from deleted_contracts where activation_type = 'assign'
            union all
            select deactivate_event_pk from deleted_contracts where deactivation_type = 'unassign'
        ) d
        where r.reassign_event_pk = d.pk and r.reassigned_at_ix < cutoff_ix
        returning 1
    )
    select
        (select count(*) from deleted_contracts),
        (select count(*) from deleted_exercises),
        (select count(*) from deleted_events),
        (select count(*) from deleted_reassignments)
    into deleted_contracts, deleted_exercises, deleted_events, deleted_reassignments;

    -- after we have removed the archived contracts, we can remove the orphaned transactions
    with deleted_transactions as (
        delete from __transactions
        where ix < cutoff_ix and not exists (
            select 1 from __contracts c
            where c.activated_at_ix < cutoff_ix and c.activated_at_ix = __transactions.ix
        )
        returning 1
    )
    select count(*) into deleted_transactions from deleted_transactions;

    -- Persist the pruning offset
    update __pruning_metadata set pruned_offset = max_pruned_offset;

    raise log 'Pruned % contracts, % exercises, % reassignments, % events and % transactions',
        deleted_contracts, deleted_exercises, deleted_reassignments, deleted_events, deleted_transactions;

    return query select pruning_boundary_offset, deleted_contracts, deleted_exercises, deleted_events,
        deleted_transactions, deleted_reassignments;
end;
$$ language plpgsql strict
   -- disable jit to avoid compile overhead on these IO-bound bulk deletes
   set jit = 'off';
comment on function prune_archived_to_offset(checkpoint."offset"%type) is
$$Prunes deactivated ledger data up to the specified offset while maintaining referential integrity.
- Removes contracts archived or unassigned prior to the offset, and their create, archive, assign and unassign events.
- Removes the reassignment log entries of those contracts.
- Removes exercises and their corresponding exercise events.
- Prunes transactions only if they no longer reference any active contracts.
- Guarantees that all currently active contracts and their history remain intact.$$;

create or replace function prune_archived_to_offset_dry_run(max_pruned_offset checkpoint."offset"%type)
    returns table
            (
                pruning_boundary_offset bigint,
                deleted_contracts integer,
                deleted_exercises integer,
                deleted_events integer,
                deleted_transactions integer,
                deleted_reassignments integer
            )
as $$
declare
    cutoff_ix checkpoint.ix%type;
    new_oldest bigint;
begin
    call __lock_maintenance('prune_archived_to_offset_dry_run');

    -- Log the offset
    raise notice 'DRY-RUN: pruning to offset: %', max_pruned_offset;

    -- Validate the provided offset (returns empty set if already pruned)
    select validation.pruning_boundary_offset into pruning_boundary_offset
    from __validate_max_pruned_offset(max_pruned_offset) as validation;

    -- Already pruned: return zeroed stats
    if pruning_boundary_offset is null then
        return query select null::bigint, 0, 0, 0, 0, 0;
        return;
    end if;

    select ix into cutoff_ix from __transactions where "offset" = pruning_boundary_offset;

    with deleted_contracts as (
        select activate_event_pk, deactivate_event_pk, activation_type, deactivation_type
        from __contracts c
        where
            -- prune contracts that were deactivated prior to cutoff
            c.deactivated_at_ix < cutoff_ix
            -- prune divulged-only contracts that existed prior to cutoff
            or (c.divulged_only and c.activated_at_ix < cutoff_ix)
    ),
    -- prune exercises that happened prior to cutoff
    deleted_exercises as (
        select exercise_event_pk from __exercises where exercised_at_ix < cutoff_ix
    ),
    -- prune create, archive and exercise events
    deleted_events as (
        select e.pk from __events e
        join (
            select activate_event_pk as pk from deleted_contracts
            union all
            select deactivate_event_pk from deleted_contracts where deactivate_event_pk is not null
            union all
            select exercise_event_pk from deleted_exercises
        ) d on d.pk = e.pk
        where e.tx_ix < cutoff_ix
    ),
    -- prune the reassignment log of the pruned contracts
    deleted_reassignments as (
        select 1 from __reassignments r
        join (
            select activate_event_pk as pk from deleted_contracts where activation_type = 'assign'
            union all
            select deactivate_event_pk as pk from deleted_contracts where deactivation_type = 'unassign'
        ) d on d.pk = r.reassign_event_pk
        where r.reassigned_at_ix < cutoff_ix
    )
    select
        (select count(*) from deleted_contracts),
        (select count(*) from deleted_exercises),
        -- use distinct to avoid counting consuming exercises twice
        (select count(distinct pk) from deleted_events),
        (select count(*) from deleted_reassignments)
    into deleted_contracts, deleted_exercises, deleted_events, deleted_reassignments;

    -- prune orphaned transactions
    select count(*) into deleted_transactions
    from __transactions
    where ix < cutoff_ix and not exists (
        select 1 from __contracts c
        where c.activated_at_ix < cutoff_ix 
            and c.activated_at_ix = __transactions.ix
            -- the contract is not divulged
            and not c.divulged_only
            -- the contract is still active, or it is deactivated at or after the cutoff
            and (c.deactivated_at_ix is null or c.deactivated_at_ix >= cutoff_ix)
    );

    raise notice 'DRY-RUN: pruning % contracts, % exercises, % reassignments, % events and % transactions',
        deleted_contracts, deleted_exercises, deleted_reassignments, deleted_events, deleted_transactions;

    return query select pruning_boundary_offset, deleted_contracts, deleted_exercises, deleted_events,
        deleted_transactions, deleted_reassignments;
end;
$$ language plpgsql strict set jit = 'off';
comment on function prune_archived_to_offset_dry_run(checkpoint."offset"%type) is
$$Dry-run of prune_archived_to_offset.$$;

create or replace function prune_to_offset(min_offset checkpoint."offset"%type)
    returns table
            (
                squash_inclusive      bigint,
                new_oldest            bigint,
                affected_transactions integer
            )
as $$
declare
    cutoff_ix        checkpoint.ix%type;
    squash_inclusive bigint;
    new_oldest       bigint;
begin
    call __lock_maintenance('prune_to_offset');

    raise warning 'Function prune_to_offset(%) is DEPRECATED.', min_offset
    using detail = 'This implementation is not thread-safe and contains performance bottlenecks.',
        hint = 'Use prune_archived_to_offset(offset) instead for better safety and speed.';

    -- Validate the provided offset (returns empty set if already pruned)
    select validation.squash_inclusive, validation.new_oldest
    into squash_inclusive, new_oldest
    from validate_pruning_offset(min_offset) as validation;

    -- Already pruned: return zeroed stats
    if squash_inclusive is null then
        return query select null::bigint, null::bigint, 0;
        return;
    end if;

    select ix into cutoff_ix from __transactions where "offset" = new_oldest;

    -- move offset of active contracts (only) to the "new genesis", i.e. the oldest offset excluded from pruning
    select count(*) into affected_transactions from __transactions where ix < cutoff_ix;
    call __delete_transactions_before(cutoff_ix);

    -- Persist the pruning offset
    -- Use new_oldest (not squash_inclusive) because prune_to_offset physically deletes
    -- all transactions before the cutoff. Setting pruned_offset = squash_inclusive would
    -- point to a deleted offset, breaking archives()/exercises() which pass
    -- coalesce(pruned_offset(), oldest_offset()) to __nearest_ix().
    update __pruning_metadata set pruned_offset = new_oldest;

    raise log 'Pruned % transactions', affected_transactions;

    return query select squash_inclusive, new_oldest, affected_transactions;
end;
$$ language plpgsql strict;
comment on function prune_to_offset(checkpoint."offset"%type) is
$$@deprecated - Use prune_archived_to_offset instead.
Prunes the database to a specified ledger offset.
Squashes all active contracts up to, and inclusive of, the given offset into the next known transaction.
WARNING: This function is not thread-safe and has significant performance bottlenecks when handling large datasets.$$;


create or replace procedure __validate_redaction_contract(contract_id __contracts.contract_id%type)
as $$
declare
    active_count integer;
    unredacted_count integer;
    total_count integer;
begin
    select count(*) filter (where c.deactivated_at_ix is null
                               or c.deactivated_at_ix > coalesce((select ix from latest_checkpoint()), -1)) as active_count,
           count(*) filter (where c.redaction_id is null) as unredacted_count,
           count(*) as total_count
        into active_count, unredacted_count, total_count
        from __contracts c
        where c.contract_id = __validate_redaction_contract.contract_id;

    if active_count > 0 then
        raise exception 'Cannot redact contract % because it is active', contract_id;
    end if;

    if total_count > 0 and unredacted_count = 0 then
        raise exception 'Cannot redact contract % because it is already redacted', contract_id;
    end if;
end;
$$ language plpgsql;

create or replace function redact_contract(contract_id __contracts.contract_id%type, redaction_id __contracts.redaction_id%type)
   returns integer
as $$
declare
    updated_contracts int;
begin
    raise notice 'Redacting payload and contract key from contract: %', contract_id;
    call __validate_redaction_contract(contract_id);
    -- Rows inserted after redaction (e.g. an assign following the redacted unassign) keep their payload; redact again once they are deactivated.
    with affected_contracts as
        (
            update __contracts c
                set payload = null,
                    contract_key = null,
                    contract_key_hash = null,
                    redaction_id = redact_contract.redaction_id
                where c.contract_id = redact_contract.contract_id and c.redaction_id is null
                returning 1
        )
        select count(*)
            into updated_contracts
            from affected_contracts;
    if updated_contracts = 0 then
        raise exception 'Cannot find contract %', contract_id;
    end if;
    return updated_contracts;
end;
$$ language plpgsql strict;
comment on function redact_contract is
    'Assign a redaction_id to a deactivated (archived or unassigned) contract by contract ID and redact its payload and contract key';

create or replace procedure __validate_redaction_exercise(event_id __events.event_id%type) as
$$
declare
    found_count integer;
begin
    select count(*) into found_count
    from exercises()
    where
        exercise_event_id = event_id and
        redaction_id is not null;
    if found_count > 0 then
        raise exception 'Cannot redact exercise with event ID % because it is already redacted', event_id;
    end if;
end;
$$ language plpgsql;

create or replace function redact_exercise(event_id __events.event_id%type, redaction_id __exercises.redaction_id%type)
    returns void as
$$
declare
    updated_exercises int;
begin
    raise notice 'Redacting argument and result from exercise with event ID: %', event_id;
    call __validate_redaction_exercise(event_id);
    with affected_exercises as
             (
                 update __exercises ex
                     set argument = null,
                         result = null,
                         redaction_id = redact_exercise.redaction_id
                     from __events ae
                     where
                         ae.pk = ex.exercise_event_pk and
                         ae.event_id = redact_exercise.event_id and
                         ex.redaction_id is null
                     returning 1
             )
    select count(*)
    into updated_exercises
    from affected_exercises;
    if updated_exercises = 0
    then raise exception 'Cannot find exercise with event ID %', event_id;
    end if;
end;
$$ language plpgsql strict;
comment on function redact_exercise(__events.event_id%type, __exercises.redaction_id%type) is
    'Assign a redaction_id to an exercise by event ID and redact its argument and result';


create or replace function validate_reset_offset(max_offset checkpoint."offset"%type)
    returns table
            (
                new_latest            bigint,
                affected_transactions integer
            )
as $$
declare
    first_offset  bigint;
    latest_offset bigint;
begin
    -- Retrieve latest and first checkpoints
    first_offset := (select "offset" from oldest_checkpoint());
    latest_offset := (select "offset" from latest_checkpoint());

    if max_offset < first_offset then
        raise exception 'Illegal reset offset % is outside lower bounds of contiguous history', max_offset;
    end if;
    if max_offset > latest_offset then
        raise exception 'Illegal reset offset % is beyond upper bounds of contiguous history', max_offset;
    end if;

    -- Resolve to the nearest surviving transaction (the exact offset may have been pruned away)
    new_latest := (select "offset" from __transactions where "offset" <= max_offset order by "offset" desc limit 1);
    affected_transactions := (select count(*) from __transactions where "offset" > new_latest);

    return query select new_latest, affected_transactions;
end;
$$ language plpgsql strict;
comment on function validate_reset_offset(checkpoint."offset"%type)
    is $$This function validates the offset for reset and returns the expected number of transactions to be affected
by the reset operation.$$;

create or replace function reset_to_offset(max_offset checkpoint."offset"%type)
    returns table
            (
                new_latest            bigint,
                affected_transactions integer
            )
as $$
declare
    cutoff_ix  checkpoint.ix%type;
    new_latest bigint;
begin
    call __lock_maintenance('reset_to_offset');

    -- try locking __watermark table or fail fast
    -- it is unsafe to run reset_to_offset while __watermark is being updated by another process
    lock table __watermark in exclusive mode nowait;

    -- log the offset
    raise notice 'Reset to offset: %', max_offset;

    -- Validate the provided offset and resolve to the nearest surviving transaction
    select validation.new_latest into new_latest from validate_reset_offset(max_offset) as validation;
    select ix into cutoff_ix from __transactions where "offset" = new_latest;

    -- delete everything after the max_offset
    select count(*) into affected_transactions from __transactions where ix > cutoff_ix;
    call __delete_transactions_after(cutoff_ix);

    -- adjust watermark and invalidate the previous PQS instance
    update __watermark
    set "offset" = new_latest,
        ix       = cutoff_ix,
        -- update the instance_id to bypass the __ensure_writer_valid check and to invalidate the previous writer
        instance_id = gen_random_uuid();

    delete from __synchronizer_times where "offset" > new_latest;

    -- adjust pruning metadata if reset goes below the pruned offset
    update __pruning_metadata
    set pruned_offset = case
            when pruned_offset is not null and new_latest < pruned_offset then new_latest
            else pruned_offset
        end;

    raise log 'Reset % transactions', affected_transactions;

    return query select new_latest, affected_transactions;
end;
$$ language plpgsql strict;
comment on function reset_to_offset(checkpoint."offset"%type) is $$Reset the database to a specified ledger offset.$$;

create or replace procedure __delete_transactions_after(cutoff_ix checkpoint.ix%type) as
$$
declare
    work_exists boolean;
begin
    select exists(select ix from __transactions where ix > cutoff_ix) into work_exists;

    if work_exists then
        delete from __contracts where activated_at_ix > cutoff_ix;
        update __contracts
        set deactivated_at_ix = null, deactivate_event_pk = null, deactivation_type = null
        where deactivated_at_ix > cutoff_ix;
        delete from __exercises where exercised_at_ix > cutoff_ix;
        delete from __events where tx_ix > cutoff_ix;
        delete from __reassignments where reassigned_at_ix > cutoff_ix;
        delete from __tmp_deactivated_contracts where deactivated_at_ix > cutoff_ix;
        delete from __transactions where ix > cutoff_ix;
    end if;
end
$$ language plpgsql;

create or replace procedure __delete_transactions_before(cutoff_ix checkpoint.ix%type) as
$$
declare
    work_exists boolean;
begin
    select exists(select ix from __transactions where ix < cutoff_ix) into work_exists;

    if work_exists then
        delete from __contracts c where
            -- prune disclosed contracts that were deactivated prior to cutoff
            c.deactivated_at_ix < cutoff_ix or
            -- prune divulged-only contracts that existed prior to cutoff
            c.divulged_only and c.activated_at_ix < cutoff_ix;
        -- prune exercises that happened prior to cutoff
        delete from __exercises where exercised_at_ix < cutoff_ix;

        -- Set the new genesis for active contracts to the cutoff_ix.
        with event_pks as (
            update __contracts
            set activated_at_ix = cutoff_ix
            where activated_at_ix < cutoff_ix
            returning activate_event_pk
        ),
        squashed_events as (
            update __events
            set tx_ix = cutoff_ix
            from event_pks
            where pk = activate_event_pk
            returning pk
        )
        update __reassignments
        set reassigned_at_ix = cutoff_ix
        from squashed_events
        where reassign_event_pk = squashed_events.pk;

        delete from __events where tx_ix < cutoff_ix;
        delete from __reassignments where reassigned_at_ix < cutoff_ix;
        delete from __transactions where ix < cutoff_ix;
    end if;
end
$$ language plpgsql;

create or replace procedure __cleanup_transactions_after_watermark() as
$$
declare
    latest_ix checkpoint.ix%type;
begin
    lock table __watermark in exclusive mode;
    select ix from latest_checkpoint() into latest_ix;
    call __delete_transactions_after(coalesce(latest_ix, 0));
    update __watermark set instance_id = current_setting('scribe.instance');
end
$$ language plpgsql;

create or replace function print_create_index_for_contract(
    name text,
    qname text,
    expression text,
    index_type text,
    index_opclass text default '',
    use_concurrently boolean default true
) returns text as $$
declare
    tpe_pk bigint;
begin
    select __contract_tpe4name(qname) tpe into tpe_pk;
    return format(
            'create index %sif not exists %I on %I using %s(%s %s)',
            case when use_concurrently then 'concurrently ' else '' end,
            '__contracts_' || tpe_pk || '_' || name || '_idx',
            '__contracts_' || tpe_pk,
            index_type,
            expression,
            index_opclass
           );
end
$$ language plpgsql;
comment on function print_create_index_for_contract is 'Returns sql statement that, when executed, will create index concurrently over payload on table partition for corresponding qualified Daml entity.';

create or replace procedure create_index_for_contract(
    name text,
    qname text,
    expression text,
    index_type text,
    index_opclass text default ''
) as $$
begin
    execute print_create_index_for_contract(
            name,
            qname,
            expression,
            index_type,
            index_opclass,
            use_concurrently => false
            );
end;
$$ language plpgsql;
comment on procedure create_index_for_contract is 'Create index over payload on table partition for corresponding qualified Daml entity, prefer print_create_index_for_contract for concurrent index creation.';

create or replace function creates(
    qname text default null,
    from_offset __transactions."offset"%type default oldest_offset(),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof contract as
$$
    select c.*
    from __contracts(qname) c
    where c.activation_type = 'create'
        and c.activated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
$$ language sql stable parallel safe;
comment on function creates(text, __transactions."offset"%type, __transactions."offset"%type) is $$Returns payload and metadata for created contracts of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Only contracts within [from_offset; to_offset] range are considered.$$;

create or replace function activations(
    qname text default null,
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof activation as
$$
select c.template_fqn,
       c.payload_type,
       c.contract_id,
       c.payload,
       c.contract_key,
       c.metadata,
       c.created_effective_at,
       c.redaction_id,
       c.package_name,
       c.package_version,
       c.package_id,
       c.signatories,
       c.observers,
       c.creation_package_id,
       c.contract_key_hash,
       c.activate_event_pk,
       c.activate_event_id,
       c.activated_at_ix,
       c.activated_at_offset,
       c.activated_at_record_time,
       c.activation_type,
       c.witnesses,
       r.source_synchronizer_id,
       c.synchronizer_id,
       c.implementation_package_name,
       c.implementation_package_version,
       c.implementation_package_id
from __contracts(qname) c
    left join __reassignments r on r.reassign_event_pk = c.activate_event_pk
where not c.divulged_only
    and c.activated_at_ix between (select __nearest_unpruned_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
$$ language sql stable parallel safe;
comment on function activations(text, __transactions."offset"%type, __transactions."offset"%type) is $$Returns a row per activation (create or assign) of contracts of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Only activations within [from_offset; to_offset] range are considered.
Divulged-only contracts are not returned.
source_synchronizer_id is NULL for creates and for the assigns recorded by the ACS import.
synchronizer_id is the target synchronizer for assigns; it is NULL on rows written by PQS 3.7 or older.
activated_at_record_time is NULL for the rows recorded by the ACS import and on rows written by PQS 3.7 or older.
implementation_package_name, implementation_package_version and implementation_package_id are NULL on template rows and on rows written by PQS 3.8 or older.
Raises an error when from_offset is before the pruned offset.$$;

create or replace function summary_creates(
    from_offset __transactions."offset"%type default oldest_offset(),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof contract_summary as
$$
    with stats as (
        select c.tpe_pk as tpe_pk, count(*) as count
        from __contracts c
        where c.activation_type = 'create'
            and c.activated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
        group by c.tpe_pk)
    select tpe.template_fqn, tpe.payload_type, stats.count
    from stats
        join __contract_tpe tpe on stats.tpe_pk = tpe.pk
$$ language sql stable parallel safe;
comment on function summary_creates(__transactions."offset"%type, __transactions."offset"%type) is 'Returns the number of created contracts per Daml fully qualified name in the [from_offset, to_offset] range.';

create or replace function exercises(
    qname text default null,
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof exercise as
$$
    select e.*
    from __exercises(qname) e
    where e.exercised_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
$$ language sql stable parallel safe;
comment on function exercises(text, __transactions."offset"%type, __transactions."offset"%type)
    is $$Returns argument, result and metadata for exercised events of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<choice-name>'
- partially qualified, e.g. '<module-path>:<choice-name>' or '<choice-name>'
Only events within [from_offset; to_offset] range are considered.$$;

create or replace function summary_exercises(
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
)
    returns table
            (
                template_fqn __exercise_tpe.template_fqn%type,
                choice_fqn   __exercise_tpe.choice_fqn%type,
                choice       text,
                consuming    bool,
                count        bigint
            ) as
$$
    with stats as (select e.tpe_pk as tpe_pk, count(*) as count
               from __exercises e
               where e.exercised_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
               group by e.tpe_pk)
    select tpe.template_fqn, tpe.choice_fqn, tpe.choice, tpe.consuming, count
    from stats
         join __exercise_tpe tpe on tpe.pk = stats.tpe_pk
$$ language sql stable parallel safe;
comment on function summary_exercises(__transactions."offset"%type, __transactions."offset"%type)
    is 'Returns the number of exercised events per Daml coordinates in the [from_offset, to_offset] range.';

create or replace function summary_reassignments(
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
)
    returns table
            (
                template_fqn           __contract_tpe.template_fqn%type,
                type                   __reassignment_type,
                source_synchronizer_id text,
                target_synchronizer_id text,
                count                  bigint
            ) as
$$
    with stats as (select r.contract_tpe_pk, r.type, r.source_synchronizer_id, r.target_synchronizer_id, count(*) as count
                   from __reassignments r
                   where r.reassigned_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
                   group by r.contract_tpe_pk, r.type, r.source_synchronizer_id, r.target_synchronizer_id)
    select tpe.template_fqn, stats.type, stats.source_synchronizer_id, stats.target_synchronizer_id, stats.count
    from stats
         join __contract_tpe tpe on tpe.pk = stats.contract_tpe_pk
$$ language sql stable parallel safe;
comment on function summary_reassignments(__transactions."offset"%type, __transactions."offset"%type)
    is 'Returns the number of assign and unassign events per Daml fully qualified name and per source and target synchronizer in the [from_offset, to_offset] range. Leaves out the assigns recorded by the ACS import.';

create or replace function active(
    qname text default null,
    "offset" __transactions."offset"%type default latest_offset()
) returns setof contract
as
$$
select c.*
from __contracts(qname) c
where c.life_ix @> (select __nearest_ix_floor("offset"))
    and not c.divulged_only -- exclude contracts that were merely divulged
    -- Deduplicate reassigned contracts by keeping the highest activated_at_record_time.
    -- Expressed as an anti-join rather than DISTINCT ON so that caller predicates (e.g. WHERE payload ->> 'x' = ?)
    -- can be pushed down to the contract index scan instead of running after a full sort.
    and not exists (
        select 1
        from __contracts newer
        where newer.tpe_pk = c.tpe_pk
            and newer.life_ix @> (select __nearest_ix_floor("offset"))
            and newer.activation_type = 'assign' -- optim: reduce dedup impact for dsync
            and newer.contract_id = c.contract_id
            and not newer.divulged_only
            and (
                    (c.activated_at_record_time is null and newer.activated_at_record_time is not null)
                    or newer.activated_at_record_time > c.activated_at_record_time
                )
    )
$$ language sql stable
                parallel safe;
comment on function active is $$Returns payload and metadata for active contracts of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Only contracts that are active at particular offset are considered.
Contracts that were only divulged are excluded from the result set.
When a contract temporarily appears active on several synchronizers,
only the assignation with the highest activated_at_record_time is returned.
$$;

create or replace function contracts(
    qname text default null,
    "offset" __transactions."offset"%type default latest_offset()
) returns setof contract
as
$$
select c.*
from __contracts(qname) c
    -- Deduplicate reassigned contracts by keeping the highest activated_at_record_time.
    -- Expressed as a LATERAL anti-join rather than NOT EXISTS, which the planner can turn into a hash anti-join
    -- that reads every contract before returning the first row.
    left join lateral (
        select newer.contract_id
        from __contracts newer
        where newer.tpe_pk = c.tpe_pk
            and (qname is null or newer.tpe_pk = __contract_tpe4name(qname))
            and newer.contract_id = c.contract_id
            and newer.activation_type = 'assign'
            and newer.activated_at_ix <= (select __nearest_ix_floor("offset"))
            and (
                    (c.activated_at_record_time is null and newer.activated_at_record_time is not null)
                    or newer.activated_at_record_time > c.activated_at_record_time
                )
        limit 1
    ) newer on newer.contract_id = c.contract_id
where c.activated_at_ix <= (select __nearest_ix_floor("offset"))
    and newer.contract_id is null
$$ language sql stable
                parallel safe;
comment on function contracts is $$Returns payload and metadata for every contract of the given Daml qualified name known at particular offset.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Unlike active(), this method also returns archived (including transient), unassigned, and divulged-only contracts. Pruned contracts are not returned.
When a contract was reassigned between synchronizers, only the assignation with the highest activated_at_record_time is returned
(the latest activation when counters are equal).
Deactivation columns are returned as stored, even when the deactivation happened after the given offset.
$$;

create or replace function summary_active(
    "offset" __transactions."offset"%type default latest_offset()
) returns setof contract_summary
as
$$
with stats as (
    select c.tpe_pk as tpe_pk, count(distinct c.contract_id) as count
    from __contracts c
    where c.life_ix @> (select __nearest_ix_floor("offset"))
        and not c.divulged_only -- exclude contracts that were merely divulged
    group by c.tpe_pk
)
select tpe.template_fqn,
       tpe.payload_type,
       stats.count
from stats
         join __contract_tpe tpe on stats.tpe_pk = tpe.pk
$$ language sql stable
                parallel safe;
comment on function summary_active is $$Returns the number of active contracts per Daml fully qualified name at particular offset.
Contracts that were only divulged are excluded from consideration.$$;

create or replace function archives(
    qname text default null,
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof contract
as
$$
    select c.template_fqn,
        c.payload_type,
        c.create_event_pk,
        c.create_event_id,
        c.created_at_ix,
        c.created_at_offset,
        c.archive_event_pk,
        c.archive_event_id,
        c.archived_at_ix,
        c.archived_at_offset,
        c.life_ix,
        c.contract_id,
        c.payload,
        c.contract_key,
        c.metadata,
        c.created_effective_at,
        c.archived_effective_at,
        c.redaction_id,
        c.package_name,
        c.package_version,
        c.package_id,
        c.signatories,
        c.observers,
        '{}'::text[], -- prevent propagation of witnesses information
        c.divulged_only,
        c.creation_package_id,
        c.contract_key_hash,
        c.activate_event_pk,
        c.activate_event_id,
        c.activated_at_ix,
        c.activated_at_offset,
        c.activated_at_record_time,
        c.activation_type,
        c.deactivate_event_pk,
        c.deactivate_event_id,
        c.deactivated_at_ix,
        c.deactivated_at_offset,
        c.deactivated_at_record_time,
        c.deactivation_type,
        c.synchronizer_id,
        c.tpe_pk,
        c.implementation_package_name,
        c.implementation_package_version,
        c.implementation_package_id
    from __contracts(qname) c
    where (c.deactivation_type is null or c.deactivation_type = 'archive')
        and c.deactivated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
$$ language sql stable
                parallel safe;
comment on function archives is $$Returns payload and metadata for archived contracts of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Only contracts within [from_offset; to_offset] range are considered.$$;

create or replace function deactivations(
    qname text default null,
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof deactivation as
$$
select c.template_fqn,
       c.payload_type,
       c.contract_id,
       c.payload,
       c.contract_key,
       c.metadata,
       c.created_effective_at,
       c.archived_effective_at,
       c.redaction_id,
       c.package_name,
       c.package_version,
       c.package_id,
       c.signatories,
       c.observers,
       c.creation_package_id,
       c.contract_key_hash,
       c.deactivate_event_pk,
       c.deactivate_event_id,
       c.deactivated_at_ix,
       c.deactivated_at_offset,
       c.deactivated_at_record_time,
       c.deactivation_type,
       e.witnesses,
       c.synchronizer_id,
       r.target_synchronizer_id,
       c.implementation_package_name,
       c.implementation_package_version,
       c.implementation_package_id
from __contracts(qname) c
    left join __reassignments r on r.reassign_event_pk = c.deactivate_event_pk
    left join __events e on e.pk = c.deactivate_event_pk
where c.deactivated_at_ix between (select __nearest_unpruned_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
$$ language sql stable parallel safe;
comment on function deactivations(text, __transactions."offset"%type, __transactions."offset"%type) is $$Returns a row per deactivation (archive or unassign) of contracts of the given Daml qualified name.
Qualified name can be:
- fully qualified, e.g. '<package-id>:<module-path>:<template-name>'
- partially qualified, e.g. '<module-path>:<template-name>' or '<template-name>'
Qualified name cannot be ambiguous.
Only deactivations within [from_offset; to_offset] range are considered.
Divulged-only contracts are not returned.
archived_effective_at is NULL for unassigns.
deactivation_type is NULL on rows archived by PQS 3.7 or older.
target_synchronizer_id is NULL for archives.
synchronizer_id is the source synchronizer for unassigns; it is NULL when the activation was written by PQS 3.7 or older.
deactivated_at_record_time is NULL on rows deactivated by PQS 3.7 or older.
implementation_package_name, implementation_package_version and implementation_package_id are NULL on template rows and on rows written by PQS 3.8 or older.
Raises an error when from_offset is before the pruned offset.$$;

create or replace function summary_archives(
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof contract_summary as
$$
    with stats as (
        select c.tpe_pk as tpe_pk, count(*) as count
        from __contracts c
        where (c.deactivation_type is null or c.deactivation_type = 'archive')
            and c.deactivated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
        group by c.tpe_pk
    )
    select tpe.template_fqn, tpe.payload_type, stats.count
    from stats
         join __contract_tpe tpe on stats.tpe_pk = tpe.pk
$$ language sql stable parallel safe;
comment on function summary_archives(__transactions."offset"%type, __transactions."offset"%type) is 'Returns the number of archived contracts per Daml fully qualified name in the [from_offset, to_offset] range.';

create or replace function summary_transients(
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns setof contract_summary
as
$$
with bounds as (
    select 
        __nearest_ix_ceil(from_offset) as lower_ix,
        __nearest_ix_floor(to_offset)  as upper_ix
),
stats as (
    select c.tpe_pk as tpe_pk, count(*) as count
    from __contracts c
            cross join bounds b
    where c.life_ix <@ int8range(
            b.lower_ix,
            -- Gap-only windows can round to lower_ix > upper_ix; clamp to empty range.
            greatest(b.lower_ix, b.upper_ix)
            )
        and b.lower_ix <= b.upper_ix -- false without a transaction in the window, whose range would be empty or unbounded below
        and not c.divulged_only -- exclude contracts that were merely divulged
    group by c.tpe_pk
)
select tpe.template_fqn,
       tpe.payload_type,
       stats.count
from stats
         join __contract_tpe tpe on stats.tpe_pk = tpe.pk
$$ language sql stable
                parallel safe;
comment on function summary_transients is $$Returns the number of transient contracts per Daml fully qualified name in the [from_offset, to_offset] range.
Contracts that were only divulged are excluded from consideration.$$;

create or replace function summary_updates(
    from_offset __transactions."offset"%type default oldest_offset(),
    to_offset __transactions."offset"%type default latest_offset()
)
    returns table
            (
                template_fqn text,
                payload_type __payload_type,
                creates      bigint,
                archives     bigint,
                assigns      bigint,
                unassigns    bigint
            ) as
$$
    with activations as (
        select c.tpe_pk as tpe_pk,
               count(*) filter (where c.activation_type = 'create') as creates,
               count(*) filter (where c.activation_type = 'assign') as assigns
        from __contracts c
        where c.activated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
        group by c.tpe_pk
    ),
    deactivations as (
        select c.tpe_pk as tpe_pk,
               count(*) filter (where c.deactivation_type is null or c.deactivation_type = 'archive') as archives,
               count(*) filter (where c.deactivation_type = 'unassign') as unassigns
        from __contracts c
        where c.deactivated_at_ix between (select __nearest_ix_ceil(from_offset)) and (select __nearest_ix_floor(to_offset))
        group by c.tpe_pk
    )
    select tpe.template_fqn,
           tpe.payload_type,
           coalesce(activations.creates, 0) as creates,
           coalesce(deactivations.archives, 0) as archives,
           coalesce(activations.assigns, 0) as assigns,
           coalesce(deactivations.unassigns, 0) as unassigns
    from (activations full outer join deactivations on activations.tpe_pk = deactivations.tpe_pk)
             join __contract_tpe tpe on activations.tpe_pk = tpe.pk or deactivations.tpe_pk = tpe.pk
$$ language sql stable parallel safe;
comment on function summary_updates(__transactions."offset"%type, __transactions."offset"%type)
    is 'Returns the number of create, archive, assign and unassign events per Daml fully qualified name in the [from_offset, to_offset] range.';

-- Contracts added to and removed from the active set over [from_offset, to_offset].
create or replace function __net_change_summary(
    from_offset __transactions."offset"%type default coalesce(pruned_offset(), oldest_offset()),
    to_offset __transactions."offset"%type default latest_offset()
) returns table (template_fqn text, payload_type __payload_type, activations bigint, deactivations bigint) as
$$
declare
    from_ix bigint;
    to_ix bigint;
    one bigint := 1;
begin
    if from_offset < pruned_offset() then
        raise exception 'Offset % is before the pruned offset %', from_offset, pruned_offset();
    end if;
    from_ix := __nearest_ix_ceil(from_offset);
    to_ix := __nearest_ix_floor(to_offset);
    return query
    with changed as ( -- whether a contract with a row activated or deactivated in the range is active before and after it
        select c.tpe_pk,
               c.contract_id,
               bool_or(c.life_ix @> (from_ix - 1)) as active_before,
               bool_or(c.life_ix @> to_ix) as active_after
        from __contracts c
        where (c.activated_at_ix between from_ix and to_ix or c.deactivated_at_ix between from_ix and to_ix)
            -- skips rows active at neither end, which can't change the result, before grouping
            and (c.life_ix @> (from_ix - 1)) <> (c.life_ix @> to_ix)
            and not c.divulged_only
        group by c.tpe_pk, c.contract_id
    ),
    stats as (
        select changed.tpe_pk,
               count(*) filter (where changed.active_after) as activations,
               count(*) filter (where changed.active_before) as deactivations
        from changed
        where changed.active_before <> changed.active_after
            and not exists ( -- a row active at both ends, which the scan above can't see, keeps the contract unchanged
                select 1
                from __contracts c
                where c.tpe_pk = changed.tpe_pk
                    and c.contract_id = changed.contract_id
                    and c.life_ix @> int8range(from_ix - 1, to_ix, '[]')
                    and not c.divulged_only
                limit one -- a parameter keeps this a per-contract probe; an anti-join would scan every active contract
            )
        group by changed.tpe_pk
    )
    select tpe.template_fqn, tpe.payload_type, stats.activations, stats.deactivations
    from stats
         join __contract_tpe tpe on tpe.pk = stats.tpe_pk;
end
$$ language plpgsql stable
    -- planning grows with the number of partitions: plan once per session, without the bounds
    set plan_cache_mode = force_generic_plan
    -- JIT compilation costs more than it saves here
    set jit = 'off';

create or replace function stakeholders(c contract) returns text[]
as
$$
select array_agg(distinct x)
from unnest(c.signatories || c.observers) t(x);
$$ language sql immutable
                strict
                parallel safe;
comment on function stakeholders(contract) is $$Helper function to simplify reference to stakeholders of a contract.$$;

create or replace function stakeholders(e exercise) returns text[]
as
$$
select array_agg(distinct x)
from unnest(e.signatories || e.observers) t(x);
$$ language sql immutable
                strict
                parallel safe;
comment on function stakeholders(exercise) is $$Helper function to simplify reference to stakeholders of an exercise\'s contract.$$;

create or replace function lookup_contract(
    contract_id __contracts.contract_id%type,
    qname text default null
) returns setof contract as
$$
select distinct on (c.tpe_pk) c.*
from __contracts(qname) c
where c.contract_id = lookup_contract.contract_id
order by c.tpe_pk, activated_at_record_time desc nulls last
$$ language sql stable;
comment on function lookup_contract is $$Look up a contract and its interface views data by contract ID.
If the contract has been reassigned, only the assignation with the highest activated_at_record_time is returned.$$;

create or replace function lookup_exercises(
    contract_id __exercises.contract_id%type,
    qname text default null
) returns setof exercise as
$$
select e.*
from __exercises(qname) e
where e.contract_id = lookup_exercises.contract_id
$$ language sql stable
                parallel safe;
comment on function lookup_exercises is 'Lookup choice exercises by contract ID.';


-- Clean up the old single-function form that was replaced by __nearest_ix_floor / __nearest_ix_ceil.
DROP FUNCTION IF EXISTS __nearest_ix(bigint);
