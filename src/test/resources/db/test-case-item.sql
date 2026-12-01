-- TEST ONLY: minimal stand-in for the order schema's CASE_ITEM table (owned by other code).
CREATE TABLE ORD.CASE_ITEM (
  ORDER_ID          VARCHAR(50)  NOT NULL,
  CASE_ITEM_ID      VARCHAR(50)  NOT NULL,
  STATUS            VARCHAR(30)  NOT NULL,
  LAST_MODIFIED_TS  TIMESTAMP    NOT NULL,
  PRIMARY KEY (ORDER_ID, CASE_ITEM_ID)
);
