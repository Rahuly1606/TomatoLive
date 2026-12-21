create table restaurants (
 id uuid primary key references accounts, address text not null, latitude double precision not null, longitude double precision not null, available boolean not null
);
create table addresses (
 id uuid primary key, customer_id uuid not null references accounts, address text not null, latitude double precision not null, longitude double precision not null
);
create index addresses_customer on addresses(customer_id);
create table menu_items (
 id uuid primary key, restaurant_id uuid not null references restaurants, name varchar(100) not null, price bigint not null check(price between 1 and 10000000)
);
create index menu_restaurant on menu_items(restaurant_id);
create table riders (
 id uuid primary key references accounts, available boolean not null default false, capacity int not null check(capacity between 1 and 10),
 active int not null default 0 check(active between 0 and capacity)
);
create table orders (
 id uuid primary key, customer_id uuid not null references accounts, restaurant_id uuid not null references restaurants,
 address text not null, latitude double precision not null, longitude double precision not null, pickup_lat double precision not null, pickup_lng double precision not null,
 subtotal bigint not null, tax bigint not null, delivery bigint not null, total bigint not null check(total=subtotal+tax+delivery),
 status text not null check(status in ('PLACED','ACCEPTED','READY','PICKED_UP','DELIVERED','CANCELLED')),
 created_at timestamptz not null default now(), updated_at timestamptz not null default now()
);
create index orders_customer on orders(customer_id,created_at desc);
create index orders_restaurant on orders(restaurant_id,created_at desc);
create index orders_status on orders(status,created_at desc);
create table order_items (
 order_id uuid references orders, item_id uuid references menu_items, name text not null, price bigint not null, quantity int not null check(quantity>0), primary key(order_id,item_id)
);
create table order_keys (
 customer_id uuid references accounts, request_key varchar(128), payload text not null, order_id uuid not null references orders deferrable initially deferred,
 primary key(customer_id,request_key)
);
create table order_history (
 id bigint generated always as identity primary key, order_id uuid not null references orders, status text not null, reason text, at timestamptz not null default now()
);
create index history_order on order_history(order_id,id);
create table payments (
 order_id uuid primary key references orders, status text not null check(status in ('PENDING','SUCCEEDED','FAILED')), event_id text
);
create table webhook_events (id text primary key,order_id uuid not null references orders,payload jsonb not null,received_at timestamptz not null default now());
create table offers (
 id uuid primary key, order_id uuid not null references orders, rider_id uuid not null references riders, status text not null check(status in ('PENDING','ACCEPTED','REJECTED','EXPIRED')),
 created_at timestamptz not null default clock_timestamp(), expires_at timestamptz not null default clock_timestamp()+interval '30 seconds',unique(order_id,rider_id)
);
create unique index single_offer on offers(order_id) where status='PENDING';
create index pending_rider on offers(rider_id,expires_at) where status='PENDING';
create index offer_expiry on offers(expires_at) where status='PENDING';
create table assignments (order_id uuid primary key references orders,rider_id uuid not null references riders,assigned_at timestamptz not null default now(),completed_at timestamptz);
create index rider_assignments on assignments(rider_id,assigned_at desc);
create table dispatch_attempts (id bigint generated always as identity primary key,order_id uuid not null references orders,reason text not null,at timestamptz not null default now());
create index attempts_order on dispatch_attempts(order_id,id desc);
create table outbox (id bigint generated always as identity primary key, order_id uuid not null references orders, due timestamptz not null default now());
create index outbox_due on outbox(due,id);
create table notifications (id bigint generated always as identity primary key,user_id uuid not null references accounts,order_id uuid not null references orders,kind text not null,at timestamptz not null default now(),is_read boolean not null default false);
create index notifications_user on notifications(user_id,id desc);
