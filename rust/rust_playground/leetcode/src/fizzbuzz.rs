use std::sync::Barrier;

/// Fizzbuzz in rust
/// https://leetcode.cn/problems/fizz-buzz-multithreaded/description/
struct Fizzbuzz {
    n: i32,
    barrier: Barrier,
}

impl Fizzbuzz {
    pub(crate) fn new(n: i32) -> Fizzbuzz {
        Self {
            n,
            barrier: Barrier::new(4),
        }
    }

    pub fn fizzbuzz(&self, print_fizzbuzz: impl Fn()) {
        for i in 1..=15 {
            self.barrier.wait();
            if i % 3 == 0 && i % 5 == 0 {
                print_fizzbuzz();
            }
        }
    }

    pub fn fizz(&self, print_fizz: impl Fn()) {
        for i in 1..=15 {
            self.barrier.wait();
            if i % 3 == 0 && i % 5 != 0 {
                print_fizz();
            }
        }
    }

    pub fn buzz(&self, print_buzz: impl Fn()) {
        for i in 1..=15 {
            self.barrier.wait();
            if i % 3 != 0 && i % 5 == 0 {
                print_buzz();
            }
        }
    }

    pub fn number(&self, print_number: impl Fn(i32)) {
        for i in 1..=15 {
            self.barrier.wait();
            if i % 3 != 0 && i % 5 != 0 {
                print_number(i);
            }
        }
    }
}

#[cfg(test)]
mod test {
    use super::*;
    use std::sync::{Arc, Mutex};
    use std::thread;

    #[test]
    fn test_fizzbuzz() {
        let n = 15;
        let res = do_something(n);
        assert_eq!(
            res,
            "1, 2, fizz, 4, buzz, fizz, 7, 8, fizz, buzz, 11, fizz, 13, 14, fizzbuzz"
        );
    }

    fn do_something(n: i32) -> String {
        let clz = Arc::new(Fizzbuzz::new(n));
        let res = Arc::new(Mutex::new(Vec::<String>::new()));

        let c = Arc::clone(&clz);
        let r = Arc::clone(&res);
        let h0 = thread::spawn(move || {
            c.fizzbuzz(|| {
                r.lock().unwrap().push("fizzbuzz".to_string());
            });
        });

        let c = Arc::clone(&clz);
        let r = Arc::clone(&res);
        let h1 = thread::spawn(move || {
            c.fizz(|| {
                r.lock().unwrap().push("fizz".to_string());
            });
        });

        let c = Arc::clone(&clz);
        let r = Arc::clone(&res);
        let h2 = thread::spawn(move || {
            c.buzz(|| {
                r.lock().unwrap().push("buzz".to_string());
            });
        });

        let c = Arc::clone(&clz);
        let r = Arc::clone(&res);
        let h3 = thread::spawn(move || {
            c.number(|i| {
                r.lock().unwrap().push(format!("{i}"));
            });
        });

        h0.join().unwrap();
        h1.join().unwrap();
        h2.join().unwrap();
        h3.join().unwrap();

        res.lock().unwrap().clone().join(", ").to_string()
    }
}
