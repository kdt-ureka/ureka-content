-- 작품 제작국·원산국 적재가 FK를 만족하도록, 현재 수집 데이터에서 사용하는 국가 코드를 심는다.
-- 검증된 이름 매핑 자료는 없으므로 name은 NULL로 두며, 기존에 관리 중인 행은 덮어쓰지 않는다.
INSERT INTO catalog.countries (country_code) VALUES
 ('AE'), ('AF'), ('AL'), ('AM'), ('AN'), ('AR'), ('AT'), ('AU'), ('AW'), ('AZ'),
 ('BA'), ('BD'), ('BE'), ('BF'), ('BG'), ('BR'), ('BT'), ('BY'), ('CA'), ('CD'),
 ('CH'), ('CL'), ('CN'), ('CO'), ('CR'), ('CU'), ('CY'), ('CZ'), ('DE'), ('DK'),
 ('DO'), ('DZ'), ('EE'), ('EG'), ('ES'), ('FI'), ('FR'), ('GB'), ('GE'), ('GR'),
 ('GT'), ('HK'), ('HR'), ('HU'), ('ID'), ('IE'), ('IL'), ('IN'), ('IQ'), ('IR'),
 ('IS'), ('IT'), ('JO'), ('JP'), ('KE'), ('KG'), ('KH'), ('KM'), ('KR'), ('KW'),
 ('KZ'), ('LB'), ('LK'), ('LT'), ('LU'), ('LV'), ('MA'), ('ME'), ('MK'), ('MN'),
 ('MO'), ('MT'), ('MU'), ('MW'), ('MX'), ('MY'), ('NG'), ('NI'), ('NL'), ('NO'),
 ('NP'), ('NZ'), ('PA'), ('PE'), ('PH'), ('PK'), ('PL'), ('PR'), ('PS'), ('PT'),
 ('PY'), ('QA'), ('RO'), ('RS'), ('RU'), ('SA'), ('SE'), ('SG'), ('SI'), ('SK'),
 ('SN'), ('SY'), ('TH'), ('TJ'), ('TN'), ('TR'), ('TW'), ('UA'), ('US'), ('UY'),
 ('UZ'), ('VE'), ('VN'), ('XK'), ('YU'), ('ZA')
ON CONFLICT (country_code) DO NOTHING;
