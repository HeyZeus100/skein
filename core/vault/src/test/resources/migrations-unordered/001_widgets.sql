CREATE TABLE widgets (
  id INTEGER PRIMARY KEY,
  name TEXT NOT NULL
);--;

CREATE INDEX idx_widgets_name ON widgets(name);--;
