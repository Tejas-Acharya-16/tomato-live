-- One row per finished order whose rider has not been given the space back yet.
-- The request that finishes the order only writes this row; a dispatch worker does the rest.
CREATE TABLE freed_slots (
    id       BIGSERIAL PRIMARY KEY,
    rider_id UUID NOT NULL REFERENCES riders(user_id)
);
